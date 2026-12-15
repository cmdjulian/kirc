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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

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

/**
 * The queue between the transfer threads ([onProgress]) and the delivering coroutine ([deliver]). It takes no lock: a
 * lock both sides share would make the coroutine wait for a transfer thread, blocking the caller's dispatcher thread.
 */
private class ProgressBridge : ProgressListener {
    /** Events in order; a [Pending] slot holds the latest PROGRESS of a blob until it is delivered. */
    private val queue = ConcurrentLinkedQueue<Pending>()

    /** The undelivered PROGRESS slot of each blob. */
    private val progressSlots = ConcurrentHashMap<Digest, Pending>()
    private val signal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var closed = false

    private class Pending(@Volatile var event: ProgressEvent)

    override fun onProgress(event: ProgressEvent) {
        if (event.kind == ProgressEvent.Kind.PROGRESS) {
            // the slot of a blob is replaced or queued atomically, so an update never lands in a slot already delivered
            progressSlots.compute(event.descriptor.digest) { _, slot ->
                slot?.also { it.event = event } ?: Pending(event).also(queue::add)
            }
        } else {
            queue.add(Pending(event))
        }
        signal.trySend(Unit)
    }

    /** No more events will come; [deliver] returns once the queue is empty. */
    fun close() {
        closed = true
        signal.trySend(Unit)
    }

    suspend fun deliver(progress: SuspendingProgress) {
        while (true) {
            currentCoroutineContext().ensureActive()
            // read before polling: once closed, every event is queued, so an empty queue then stays empty
            val done = closed
            val pending = queue.poll()
            if (pending == null) {
                if (done) return
                signal.receive()
                continue
            }
            // a PROGRESS slot taken out of the queue gets no further updates once it left the map: the next one queues anew
            if (pending.event.kind == ProgressEvent.Kind.PROGRESS) {
                progressSlots.remove(pending.event.descriptor.digest, pending)
            }
            deliverOne(progress, pending.event)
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
