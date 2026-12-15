package de.cmdjulian.kirc.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long a shutdown (Ctrl+C, SIGTERM) waits for the running command to unwind and delete its temp files. */
internal val SHUTDOWN_GRACE_PERIOD: Duration = 5.seconds

/**
 * Registers a JVM shutdown hook that cancels [job] on SIGINT/SIGTERM and waits up to [gracePeriod] for it to complete,
 * then calls [onInterrupted] if the job was still running when the signal came (to report the interruption).
 *
 * Without it the JVM halts right after its hooks ran, so the command's threads never unwind and the `finally` / `use`
 * blocks that delete spool files, prefetch directories and partial layouts never run. Cancelling the job interrupts
 * the virtual threads blocked in kirc calls, so that cleanup finishes before the hook returns. The returned hook must
 * be removed with [Runtime.removeShutdownHook] once the command finished normally.
 */
internal fun cancelOnShutdown(job: Job, gracePeriod: Duration = SHUTDOWN_GRACE_PERIOD, onInterrupted: () -> Unit = {}): Thread {
    val hook = Thread({
        if (!job.isCompleted) {
            val _ = cancelAndAwait(job, gracePeriod)
            onInterrupted()
        }
    }, "kirc-shutdown")
    Runtime.getRuntime().addShutdownHook(hook)
    return hook
}

/**
 * Cancels [job] and blocks the calling (non-coroutine) thread until it completed or [gracePeriod] elapsed.
 *
 * @return `true` if the job completed in time.
 */
internal fun cancelAndAwait(job: Job, gracePeriod: Duration): Boolean {
    if (job.isCompleted) return true
    val done = CountDownLatch(1)
    job.invokeOnCompletion { done.countDown() }
    job.cancel(CancellationException("kirc interrupted by shutdown signal"))
    return try {
        done.await(gracePeriod.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}

/**
 * Like [runCatching], but rethrows a [CancellationException]: a fallback for an optional part of a command's result
 * (e.g. the tags of `inspect`) must not swallow the cancel of a shutdown (Ctrl+C, SIGTERM) and go on to print a
 * complete-looking result after the user cancelled.
 */
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> runCatchingUnlessCancelled(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}

/**
 * Runs blocking CLI work (file I/O, gzip) on [context] so that cancelling the command (a shutdown, see
 * [cancelOnShutdown]) interrupts it, and its cleanup runs before the JVM halts. Code on the command's own thread is
 * never interrupted. Whatever the interrupted [block] ends with (`InterruptedException`, the
 * `ClosedByInterruptException` of a file channel, ...) is thrown as a [CancellationException] once the command is
 * cancelled, so a cancel never turns into a failure.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun <T> runInterruptibly(context: CoroutineContext = Dispatchers.IO, block: () -> T): T = try {
    runInterruptible(context, block)
} catch (e: Throwable) {
    if (e !is CancellationException && !currentCoroutineContext().isActive) {
        throw CancellationException("cancelled", e)
    }
    throw e
}

/**
 * This stream, throwing [InterruptedException] on the next read once the reading thread is interrupted (a cancelled
 * command, see [runInterruptibly]). Needed for streams that ignore interrupts: the channels behind
 * `Files.newInputStream` are uninterruptible, and so are `System.in` and pipes. Closing it closes this stream.
 */
internal fun InputStream.checkingInterrupts(): InputStream = object : FilterInputStream(this) {
    override fun read(): Int {
        checkInterrupted()
        return super.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        checkInterrupted()
        return super.read(b, off, len)
    }

    private fun checkInterrupted() {
        if (Thread.interrupted()) throw InterruptedException("interrupted while reading")
    }
}

/**
 * [source] as a stream whose reads end with [InterruptedException] once the reading thread is interrupted, even a read
 * that waits for a stalled producer. A read blocked in `System.in` or on a pipe ignores interrupts (and a file channel's
 * interrupt-close cannot reach a virtual thread blocked in it), so a daemon thread reads [source] ahead in chunks and
 * the reader takes them from a queue, which an interrupt ends. After an interrupt the daemon thread may stay blocked
 * until the producer writes again or ends, but it never keeps the JVM alive. Closing the result closes [source] when
 * [closeSource] is set, once the daemon thread is done with it.
 */
internal fun readingInterruptibly(source: InputStream, closeSource: Boolean): InputStream = ReadAheadInputStream(source, closeSource)

private class ReadAheadInputStream(private val source: InputStream, private val closeSource: Boolean) : InputStream() {
    private sealed interface Chunk

    private class Data(val bytes: ByteArray, val length: Int) : Chunk

    private object End : Chunk

    private class Failure(val error: IOException) : Chunk

    private val queue = ArrayBlockingQueue<Chunk>(READ_AHEAD_CHUNKS)

    @Volatile
    private var closed = false
    private var current: Data? = null
    private var position = 0
    private var ended = false

    private val pump: Thread = Thread.ofPlatform().daemon().name("kirc-read-ahead").start(::pumpSource)

    private fun pumpSource() {
        try {
            while (!closed) {
                val buffer = ByteArray(READ_AHEAD_CHUNK_SIZE)
                val n = source.read(buffer)
                if (n < 0) {
                    queue.put(End)
                    return
                }
                queue.put(Data(buffer, n))
            }
        } catch (e: IOException) {
            putUnlessClosed(Failure(e))
        } catch (e: RuntimeException) {
            putUnlessClosed(Failure(IOException(e)))
        } catch (_: InterruptedException) {
            // closed while the queue was full
        } finally {
            if (closeSource) closeQuietly()
        }
    }

    private fun putUnlessClosed(chunk: Chunk) {
        try {
            queue.put(chunk)
        } catch (_: InterruptedException) {
            // closed while the queue was full
        }
    }

    private fun closeQuietly() {
        try {
            source.close()
        } catch (_: IOException) {
            // the reader is done with the source
        }
    }

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and BYTE_MASK
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (Thread.interrupted()) throw InterruptedException("interrupted while reading")
        if (closed) throw IOException("stream closed")
        if (len == 0) return 0
        val data = nextData() ?: return -1
        val n = minOf(len, data.length - position)
        System.arraycopy(data.bytes, position, b, off, n)
        position += n
        return n
    }

    private fun nextData(): Data? {
        current?.let { if (position < it.length) return it }
        if (ended) return null
        val chunk: Chunk = queue.take()
        return when (chunk) {
            is Data -> chunk.also {
                current = it
                position = 0
            }

            End -> {
                ended = true
                current = null
                null
            }

            is Failure -> {
                ended = true
                throw chunk.error
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        queue.clear()
        pump.interrupt() // ends a put on a full queue; a blocked read ends with the producer
    }

    private companion object {
        const val READ_AHEAD_CHUNK_SIZE = 64 * 1024
        const val READ_AHEAD_CHUNKS = 4
        const val BYTE_MASK = 0xff
    }
}
