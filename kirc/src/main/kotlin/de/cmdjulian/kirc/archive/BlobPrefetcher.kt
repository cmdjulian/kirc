package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.BlobProgress
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.Descriptor
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One uncached blob to download and write into the archive at [path]. */
internal class BlobTask(val path: String, val imageIndex: Int, val descriptor: Descriptor, val image: ExportImage)

/**
 * Streams the largest blob directly into the archive while concurrently prefetching up to `parallelism - 1` further
 * blobs into owner-only temporary spool files, bounded by [spoolBudgetBytes].
 *
 * Every spooled blob is verified (digest and size) before it is appended. Any failure cancels all other downloads and
 * surfaces as the first failure; a caller interrupt aborts all downloads, cleans up all spool files, and throws
 * `InterruptedException`. A caller interrupt that arrives on any other exit (a failure, or success) stays set on the
 * calling thread. No virtual thread or spool file outlives [run].
 */
@Suppress("LongParameterList") // the prefetch settings; most have defaults
internal class BlobPrefetcher(
    tasks: List<BlobTask>,
    parallelism: Int,
    private val progressListener: ProgressListener,
    private val downloader: BlobDownloader,
    private val spoolDirectory: Path? = null,
    private val spoolBudgetBytes: Long = DEFAULT_SPOOL_BUDGET_BYTES,
    private val totalBlobs: Int? = null,
) {
    private class CompletedSpool(val task: BlobTask, val file: Path)

    private sealed interface NextWork {
        class Direct(val task: BlobTask) : NextWork
        class Spooled(val spool: CompletedSpool) : NextWork
    }

    private val maxPrefetch = parallelism - 1
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val pending = ArrayDeque(tasks.sortedByDescending { it.descriptor.size })
    private val completed = ArrayDeque<CompletedSpool>()
    private val activeThreads = HashSet<Thread>()
    private val startedThreads = ArrayList<Thread>()
    private val writerThread = Thread.currentThread()

    private var inFlightCount = 0
    private var spoolBytesUsed = 0L
    private var failure: Throwable? = null
    private var closed = false
    private var callerInterrupted = false

    /** Whether [recordFailureLocked] interrupted the writer; only that interrupt is the prefetcher's to clear. */
    private var interruptedWriter = false
    private var spoolDir: Path? = null

    @Volatile
    private var writerDownloading = false

    @Throws(InterruptedException::class)
    fun run(transferred: LongArray, writeEntry: (BlobTask, (OutputStream) -> Unit) -> Unit) {
        if (pending.isEmpty()) return
        var throwingInterrupt = false
        try {
            val first = lock.withLock {
                pending.removeFirst().also { launchPrefetchesLocked() }
            }
            streamDirect(first, transferred, writeEntry)
            while (true) {
                val next = acquireNextWork() ?: break
                when (next) {
                    is NextWork.Direct -> streamDirect(next.task, transferred, writeEntry)
                    is NextWork.Spooled -> appendSpool(next.spool, transferred, writeEntry)
                }
            }
        } catch (e: InterruptedException) {
            throwingInterrupt = true
            lock.withLock {
                callerInterrupted = true
                closed = true
                if (failure == null) failure = e
                activeThreads.forEach { it.interrupt() }
                changed.signalAll()
            }
            throw e
        } catch (e: Throwable) {
            lock.withLock {
                closed = true
                if (failure == null) failure = e
                activeThreads.forEach { it.interrupt() }
                changed.signalAll()
            }
            throw lock.withLock { failure } ?: e
        } finally {
            val threadsToJoin = lock.withLock {
                closed = true
                activeThreads.forEach { it.interrupt() }
                changed.signalAll()
                startedThreads.toList()
            }
            // Unlike Transfers.joinUninterruptibly, keep an interrupt that arrives here unless one is thrown already.
            if (joinAll(threadsToJoin) && !throwingInterrupt) Thread.currentThread().interrupt()
            val remaining = lock.withLock {
                val list = completed.toList()
                completed.clear()
                list
            }
            remaining.forEach { runCatching { Files.deleteIfExists(it.file) } }
            spoolDir?.let { dir ->
                runCatching {
                    Files.newDirectoryStream(dir).use { entries ->
                        entries.forEach { runCatching { Files.deleteIfExists(it) } }
                    }
                    Files.deleteIfExists(dir)
                }
            }
        }
    }

    private fun streamDirect(task: BlobTask, transferred: LongArray, writeEntry: (BlobTask, (OutputStream) -> Unit) -> Unit) {
        if (Thread.interrupted()) throw InterruptedException()
        val progress = BlobProgress(progressListener, task.descriptor, totalBlobs)
        writeEntry(task) { out ->
            // A prefetch may have failed while the entry header was being written (possibly blocked on a slow sink).
            // It could not interrupt the writer then, so check under the lock before downloading the blob at all.
            lock.withLock {
                failure?.let { throw it }
                writerDownloading = true
            }
            try {
                downloader.download(task.image, task.descriptor) { input ->
                    progress.track(input).copyTo(out, Compression.BUFFER_SIZE)
                }
            } catch (e: InterruptedException) {
                lock.withLock {
                    if (interruptedWriter && !callerInterrupted) {
                        interruptedWriter = false
                        Thread.interrupted()
                        throw checkNotNull(failure) { "the writer was interrupted without a failure" }
                    }
                    callerInterrupted = true
                }
                throw e
            } finally {
                writerDownloading = false
                lock.withLock {
                    // Clear only the interrupt the prefetcher sent; a caller interrupt stays set.
                    if (interruptedWriter) {
                        interruptedWriter = false
                        Thread.interrupted()
                    }
                }
            }
        }
        transferred[task.imageIndex] += task.descriptor.size
        progress.finished(ProgressEvent.Kind.COMPLETED)
    }

    private fun appendSpool(spool: CompletedSpool, transferred: LongArray, writeEntry: (BlobTask, (OutputStream) -> Unit) -> Unit) {
        try {
            writeEntry(spool.task) { out ->
                Files.newInputStream(spool.file).use { input ->
                    input.copyTo(out, Compression.BUFFER_SIZE)
                }
            }
            transferred[spool.task.imageIndex] += spool.task.descriptor.size
        } finally {
            runCatching { Files.deleteIfExists(spool.file) }
            lock.withLock {
                spoolBytesUsed -= spool.task.descriptor.size
                if (!closed && failure == null) {
                    try {
                        launchPrefetchesLocked()
                    } catch (e: Throwable) {
                        recordFailureLocked(e)
                    }
                }
            }
        }
    }

    private fun acquireNextWork(): NextWork? = lock.withLock {
        while (true) {
            failure?.let { throw it }
            if (Thread.interrupted()) throw InterruptedException()
            completed.removeFirstOrNull()?.let { return@withLock NextWork.Spooled(it) }
            pending.removeFirstOrNull()?.let { return@withLock NextWork.Direct(it) }
            if (inFlightCount > 0) {
                changed.await()
                continue
            }
            return@withLock null
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun launchPrefetchesLocked() {
        while (!closed && failure == null && inFlightCount < maxPrefetch) {
            val iterator = pending.iterator()
            var chosen: BlobTask? = null
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (spoolBytesUsed + candidate.descriptor.size <= spoolBudgetBytes) {
                    iterator.remove()
                    chosen = candidate
                    break
                }
            }
            if (chosen == null) break

            val dir = spoolDir ?: createOwnerOnlyTempDirectory(spoolDirectory).also { spoolDir = it }
            val spoolFile = createOwnerOnlyTempFile(dir, "blob-${chosen.descriptor.digest.hex.take(12)}-")
            inFlightCount++
            spoolBytesUsed += chosen.descriptor.size
            val task = chosen
            val thread = Thread.ofVirtual().name("kirc-export-prefetch-${startedThreads.size}").unstarted {
                runPrefetch(task, spoolFile)
            }
            activeThreads += thread
            startedThreads += thread
            Transfers.alive.incrementAndGet()
            thread.start()
        }
    }

    private fun runPrefetch(task: BlobTask, spoolFile: Path) {
        var success = false
        try {
            val progress = BlobProgress(progressListener, task.descriptor, totalBlobs)
            var bytesWritten = 0L
            downloader.download(task.image, task.descriptor) { input ->
                Files.newOutputStream(spoolFile).use { out ->
                    bytesWritten = progress.track(input).copyTo(out, Compression.BUFFER_SIZE)
                }
            }
            if (bytesWritten != task.descriptor.size) {
                throw IOException(
                    "blob ${task.descriptor.digest} size mismatch: expected ${task.descriptor.size}, got $bytesWritten",
                )
            }
            progress.finished(ProgressEvent.Kind.COMPLETED)
            lock.withLock {
                if (!closed && failure == null) {
                    completed.addLast(CompletedSpool(task, spoolFile))
                    success = true
                }
            }
        } catch (e: Throwable) {
            lock.withLock {
                if (failure == null && !closed) {
                    recordFailureLocked(e)
                }
            }
        } finally {
            try {
                if (!success) {
                    runCatching { Files.deleteIfExists(spoolFile) }
                }
                lock.withLock {
                    if (!success) {
                        spoolBytesUsed -= task.descriptor.size
                    }
                    inFlightCount--
                    activeThreads.remove(Thread.currentThread())
                    if (success && !closed && failure == null) {
                        try {
                            launchPrefetchesLocked()
                        } catch (e: Throwable) {
                            recordFailureLocked(e)
                        }
                    }
                    changed.signalAll()
                }
            } finally {
                Transfers.alive.decrementAndGet()
            }
        }
    }

    private fun recordFailureLocked(e: Throwable) {
        failure = e
        closed = true
        activeThreads.forEach { if (it !== Thread.currentThread()) it.interrupt() }
        if (writerDownloading) {
            interruptedWriter = true
            writerThread.interrupt()
        }
        changed.signalAll()
    }

    companion object {
        /** Waits for all [threads] to end, even when interrupted; returns whether an interrupt arrived meanwhile. */
        private fun joinAll(threads: List<Thread>): Boolean {
            var interrupted = false
            for (thread in threads) {
                while (true) {
                    try {
                        thread.join()
                        break
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            }
            return interrupted
        }

        /**
         * Default maximum total bytes held across in-flight and completed spool files (512 MiB).
         * Large enough to prefetch multiple typical layers concurrently, small enough to avoid exhausting
         * RAM-backed `/tmp` filesystems.
         */
        const val DEFAULT_SPOOL_BUDGET_BYTES: Long = 512L * 1024 * 1024

        private fun createOwnerOnlyTempDirectory(parent: Path?): Path {
            val dir = if (parent != null) Files.createTempDirectory(parent, "kirc-export-") else Files.createTempDirectory("kirc-export-")
            try {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
            } catch (_: UnsupportedOperationException) {
                // non-POSIX filesystem
            }
            return dir
        }

        private fun createOwnerOnlyTempFile(dir: Path, prefix: String): Path {
            val file = Files.createTempFile(dir, prefix, ".blob")
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
            } catch (_: UnsupportedOperationException) {
                // non-POSIX filesystem
            }
            return file
        }
    }
}
