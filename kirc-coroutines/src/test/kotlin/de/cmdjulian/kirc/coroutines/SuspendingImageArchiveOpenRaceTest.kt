package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.archive.ArchiveBuilder
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.tempFileDirectory
import de.cmdjulian.kirc.waitUntil
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * W07: a cancellation that discards an archive [SuspendingImageArchive.open] already opened closes it (and deletes its
 * spool file) on a virtual thread, like [SuspendingImageArchive.close], not on the caller's dispatcher thread; a blocking
 * cleanup there must not turn the cancellation into a failure.
 */
@Timeout(60)
class SuspendingImageArchiveOpenRaceTest {
    @Test
    fun `a cancellation that discards the opened archive closes it off the caller's thread`() {
        val image = ImageBuilder.image(Platform("linux", "amd64"), docker = true)
        val tar = ArchiveBuilder.tar(ArchiveBuilder.legacy(Saved(image, "app:v1")))
        // The caller's coroutine runs on this single thread, named like the test thread: blockingTest counts it as a
        // thread that must not block (like a Dispatchers.Default worker), so a cleanup blocking it fails there.
        val callerThread = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("Test worker-archive-caller").factory())
        val base = callerThread.asCoroutineDispatcher()
        // The archive is read only after a task ran on the caller's thread, i.e. once the caller suspended in withContext,
        // so the open can never complete before the caller suspended (and the cancel below always lands).
        val gate = AtomicBoolean()
        val input = object : FilterInputStream(ByteArrayInputStream(tar)) {
            private fun awaitCaller() {
                if (gate.compareAndSet(false, true)) callerThread.submit {}.get(10, TimeUnit.SECONDS)
            }

            override fun read(): Int {
                awaitCaller()
                return super.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                awaitCaller()
                return super.read(b, off, len)
            }
        }
        val spooled = spoolFiles()
        val cancelled = AtomicBoolean()
        lateinit var job: Job
        // The resumption after the archive was opened is dispatched from the facade's virtual thread: the job is
        // cancelled exactly then (a withTimeout or a parent cancel landing at that moment), so withContext discards it.
        val caller = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (Thread.currentThread().isVirtual && cancelled.compareAndSet(false, true)) job.cancel()
                base.dispatch(context, block)
            }
        }
        try {
            runBlocking {
                job = launch(caller, start = CoroutineStart.LAZY) { SuspendingImageArchive.open(input).close() }
                job.start()
                job.join()
            }
            withClue("the cancellation landed after the archive was opened") { cancelled.get().shouldBeTrue() }
            withClue("the job was cancelled, not failed") { job.isCancelled.shouldBeTrue() }
            withClue("the spool file of the discarded archive is deleted") { waitUntil { (spoolFiles() - spooled).isEmpty() } }
        } finally {
            (spoolFiles() - spooled).forEach { Files.deleteIfExists(tempFileDirectory.resolve(it)) }
            base.close()
        }
    }
}
