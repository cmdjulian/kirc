package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.model.Digest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A suspending progress callback of the coroutine facade, see [SuspendingImageOperations]. */
internal typealias SuspendingProgress = suspend (ProgressEvent) -> Unit

/**
 * Runs [transfer] with a [ProgressListener] that hands its events to [progress] in the caller's coroutine context, one
 * at a time; without [progress] the listener is `null` and nothing else happens.
 *
 * The listener runs on the transfer threads and only enqueues: it never waits for [progress], so a slow callback does
 * not slow the transfer. While an event waits, a newer [ProgressEvent.Kind.PROGRESS] of the same blob replaces an
 * older one; [ProgressEvent.Kind.STARTED] and the final events are always delivered, in the order of each blob. This
 * returns when [transfer] returned and every event was delivered. If [progress] throws, [transfer] is cancelled
 * (interrupting the blocking call) and the exception is thrown here (a `CancellationException` while the caller is
 * active, e.g. from a `withTimeout` inside [progress], wrapped in an [IllegalStateException]); cancelling the caller
 * cancels both.
 */
internal suspend fun <T> withProgress(progress: SuspendingProgress?, transfer: suspend (ProgressListener?) -> T): T {
    if (progress == null) return transfer(null)
    return coroutineScope {
        val bridge = ProgressBridge()
        // a child in the caller's context: it runs on the caller's dispatcher while the transfer suspends
        val delivery = launch { bridge.deliver(progress) }
        val result = try {
            transfer(bridge)
        } finally {
            bridge.close()
        }
        delivery.join()
        result
    }
}

/** The queue between the transfer threads ([onProgress]) and the delivering coroutine ([deliver]). */
private class ProgressBridge : ProgressListener {
    private val lock = ReentrantLock()

    /** Events in order; a [Pending] slot holds the latest PROGRESS of a blob until it is delivered. */
    private val queue = ArrayDeque<Pending>()

    /** The undelivered PROGRESS slot of each blob. */
    private val progressSlots = HashMap<Digest, Pending>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var closed = false

    private class Pending(var event: ProgressEvent)

    override fun onProgress(event: ProgressEvent) {
        lock.withLock {
            if (event.kind == ProgressEvent.Kind.PROGRESS) {
                val slot = progressSlots[event.descriptor.digest]
                if (slot != null) {
                    slot.event = event
                    return
                }
                Pending(event).also { progressSlots[event.descriptor.digest] = it }.let(queue::addLast)
            } else {
                queue.addLast(Pending(event))
            }
        }
        signal.trySend(Unit)
    }

    /** No more events will come; [deliver] returns once the queue is empty. */
    fun close() {
        lock.withLock { closed = true }
        signal.trySend(Unit)
    }

    suspend fun deliver(progress: SuspendingProgress) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val next = lock.withLock {
                val pending = queue.removeFirstOrNull()
                if (pending == null && closed) return
                // a PROGRESS slot taken out of the queue gets no further updates: the next one queues anew
                if (pending != null && pending.event.kind == ProgressEvent.Kind.PROGRESS) {
                    progressSlots.remove(pending.event.descriptor.digest)
                }
                pending?.event
            }
            if (next == null) signal.receive() else deliverOne(progress, next)
        }
    }

    /**
     * Calls [progress] with [event]. A `CancellationException` it throws while this coroutine is still active (e.g. the
     * `TimeoutCancellationException` of a `withTimeout` inside it) is a failure of the lambda, not a cancellation: it
     * would end this child silently and leave the transfer running, so it is rethrown as an [IllegalStateException],
     * which cancels the transfer.
     */
    private suspend fun deliverOne(progress: SuspendingProgress, event: ProgressEvent) {
        try {
            progress(event)
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw IllegalStateException("the progress lambda threw a CancellationException: ${e.message}", e)
        }
    }
}
