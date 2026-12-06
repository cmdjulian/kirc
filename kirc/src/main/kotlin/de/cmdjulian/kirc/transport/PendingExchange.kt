package de.cmdjulian.kirc.transport

import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * An exchange of [thread] waiting in `HttpTransport.execute` for the response headers. If neither request body
 * progress ([touch]) nor the response arrives within the timeout, the watchdog interrupts [thread], which aborts the
 * exchange by the transport contract; [finish] then tells the timeout apart from an interrupt by someone else.
 */
internal class PendingExchange(private val thread: Thread, private val timeoutNanos: Long) : Watched {
    @Volatile
    private var lastActivity = System.nanoTime()
    private val state = AtomicInteger(WAITING)

    @Volatile
    private var interruptSent = false

    @Volatile
    private var alreadyInterrupted = false

    /** Records progress of the request body. */
    fun touch() {
        lastActivity = System.nanoTime()
    }

    override fun check(now: Long) {
        if (now - lastActivity > timeoutNanos && state.compareAndSet(WAITING, TIMED_OUT)) {
            if (thread.isInterrupted) {
                alreadyInterrupted = true
            } else {
                thread.interrupt()
            }
            interruptSent = true
        }
    }

    /**
     * Stops watching. Returns whether the exchange timed out; the watchdog's interrupt is consumed then, so it does
     * not leak into later blocking calls, while an interrupt that was already pending on [thread] is preserved.
     */
    fun finish(): Boolean {
        if (state.compareAndSet(WAITING, DONE)) return false
        while (!interruptSent) Thread.onSpinWait()
        if (alreadyInterrupted) return false
        Thread.interrupted()
        return true
    }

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
