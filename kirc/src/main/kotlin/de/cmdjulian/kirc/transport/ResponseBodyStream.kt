package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RequestTimeoutException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Something [Watchdog] checks periodically. */
internal fun interface Watched {
    /** Aborts whatever is watched if it has been idle for too long; [now] is `System.nanoTime()`. */
    fun check(now: Long)
}

/**
 * Aborts stalled exchanges, so a silent connection cannot hang a transfer forever: response bodies whose reads block
 * for too long ([ResponseBodyStream]) and exchanges still waiting for response headers ([PendingExchange]). One
 * virtual thread checks everything registered every [period]; it is started on first use.
 */
internal class Watchdog(private val period: Duration) : AutoCloseable {
    private val watched: MutableSet<Watched> = ConcurrentHashMap.newKeySet()
    private val started = AtomicBoolean()

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var closed = false

    fun register(item: Watched) {
        watched.add(item)
        if (!closed && started.compareAndSet(false, true)) {
            thread = Thread.ofVirtual().name("kirc-watchdog").start(::run)
        }
    }

    fun unregister(item: Watched) {
        watched.remove(item)
    }

    private fun run() {
        while (!closed) {
            try {
                Thread.sleep(period)
            } catch (_: InterruptedException) {
                return
            }
            val now = System.nanoTime()
            watched.forEach { it.check(now) }
        }
    }

    override fun close() {
        closed = true
        thread?.interrupt()
    }

    companion object {
        /** A check period that notices a timeout of [shortest] with at most 25 % delay. */
        fun periodFor(shortest: Duration): Duration =
            shortest.dividedBy(4).coerceIn(Duration.ofMillis(5), Duration.ofSeconds(1))
    }
}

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

    /** Records progress of the request body. */
    fun touch() {
        lastActivity = System.nanoTime()
    }

    override fun check(now: Long) {
        if (now - lastActivity > timeoutNanos && state.compareAndSet(WAITING, TIMED_OUT)) {
            thread.interrupt()
            interruptSent = true
        }
    }

    /**
     * Stops watching. Returns whether the exchange timed out; the watchdog's interrupt is consumed then, so it does
     * not leak into later blocking calls.
     */
    fun finish(): Boolean {
        if (state.compareAndSet(WAITING, DONE)) return false
        while (!interruptSent) Thread.onSpinWait()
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
internal class ProgressInputStream(delegate: InputStream, private val onProgress: () -> Unit) :
    FilterInputStream(delegate) {
    override fun read(): Int = super.read().also { onProgress() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { onProgress() }
}

/**
 * The response body handed out by kirc: translates I/O failures into [NetworkException] and, with a [watchdog], aborts
 * reads that block for longer than [idleTimeout] with a [RequestTimeoutException]. `InterruptedException` passes
 * unchanged.
 */
internal class ResponseBodyStream(
    private val delegate: InputStream,
    private val description: String,
    private val watchdog: Watchdog?,
    private val idleTimeout: Duration?,
) : InputStream(), Watched {
    private val timeoutNanos = idleTimeout?.toNanos() ?: Long.MAX_VALUE

    @Volatile
    private var readingSince = NOT_READING

    @Volatile
    private var timedOut = false
    private val closed = AtomicBoolean()

    init {
        if (watchdog != null && idleTimeout != null) watchdog.register(this)
    }

    override fun read(): Int = io { delegate.read() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = io { delegate.read(b, off, len) }

    override fun skip(n: Long): Long = io { delegate.skip(n) }

    override fun available(): Int = if (closed.get()) 0 else io { delegate.available() }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            watchdog?.unregister(this)
            try {
                delegate.close()
            } catch (_: IOException) {
                // the exchange is released either way
            }
        }
    }

    override fun check(now: Long) {
        val since = readingSince
        if (since != NOT_READING && now - since > timeoutNanos && !timedOut) {
            timedOut = true
            close()
        }
    }

    private inline fun <T> io(block: () -> T): T {
        if (timedOut) throw timeout(null)
        readingSince = System.nanoTime().let { if (it == NOT_READING) it + 1 else it }
        try {
            val result = block()
            if (timedOut) throw timeout(null)
            return result
        } catch (e: IOException) {
            if (timedOut) throw timeout(e)
            if (closed.get()) throw NetworkException("$description: response body is closed", e)
            throw NetworkException("$description: reading the response failed: ${e.message}", e)
        } finally {
            readingSince = NOT_READING
        }
    }

    private fun timeout(cause: IOException?) = RequestTimeoutException(
        "$description: no data received for ${idleTimeout?.toMillis()} ms, connection closed",
        cause,
    )

    private companion object {
        const val NOT_READING = Long.MIN_VALUE
    }
}
