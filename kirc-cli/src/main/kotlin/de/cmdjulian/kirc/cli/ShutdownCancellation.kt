package de.cmdjulian.kirc.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long a shutdown (Ctrl+C, SIGTERM) waits for the running command to unwind and delete its temp files. */
internal val SHUTDOWN_GRACE_PERIOD: Duration = 5.seconds

/**
 * Registers a JVM shutdown hook that cancels [job] on SIGINT/SIGTERM and waits up to [gracePeriod] for it to complete.
 *
 * Without it the JVM halts right after its hooks ran, so the command's threads never unwind and the `finally` / `use`
 * blocks that delete spool files, prefetch directories and partial layouts never run. Cancelling the job interrupts
 * the virtual threads blocked in kirc calls, so that cleanup finishes before the hook returns. The returned hook must
 * be removed with [Runtime.removeShutdownHook] once the command finished normally.
 */
internal fun cancelOnShutdown(job: Job, gracePeriod: Duration = SHUTDOWN_GRACE_PERIOD): Thread {
    val hook = Thread({ cancelAndAwait(job, gracePeriod) }, "kirc-shutdown")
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
