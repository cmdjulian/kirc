package de.cmdjulian.kirc.transport

import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * An exchange that runs [task] on a virtual thread of its own ([worker]) while the caller waits for the response
 * headers. If neither request body progress ([touch]) nor the response arrives within the timeout, the watchdog
 * interrupts [worker], which aborts the exchange by the transport contract. [worker] is never the caller's thread: the
 * caller's interrupt flag stays its own, so a cancel by the caller can never be mistaken for a timeout or swallowed by
 * one.
 */
internal class PendingExchange(private val timeoutNanos: Long, task: (PendingExchange) -> Unit) : Watched {
    /** The thread running the exchange; started by [start]. */
    internal val worker: Thread = Thread.ofVirtual().name("kirc-exchange").unstarted { task(this) }

    @Volatile
    private var lastActivity = System.nanoTime()
    private val state = AtomicInteger(WAITING)

    /** Records progress of the request body. */
    fun touch() {
        lastActivity = System.nanoTime()
    }

    /** Starts the exchange. */
    fun start() = worker.start()

    override fun check(now: Long) {
        if (now - lastActivity > timeoutNanos && state.compareAndSet(WAITING, TIMED_OUT)) worker.interrupt()
    }

    /** Stops watching. Returns whether the exchange timed out. */
    fun finish(): Boolean = state.getAndSet(DONE) == TIMED_OUT

    private companion object {
        const val WAITING = 0
        const val DONE = 1
        const val TIMED_OUT = 2
    }
}

/** Calls [onProgress] after every read, so a [PendingExchange] sees that the request body is being sent. */
internal class ProgressInputStream(delegate: InputStream, private val onProgress: () -> Unit) : FilterInputStream(delegate) {
    override fun read(): Int = super.read().also { onProgress() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { onProgress() }
}
