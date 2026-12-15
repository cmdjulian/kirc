package de.cmdjulian.kirc.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import java.io.FilterInputStream
import java.io.InputStream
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
