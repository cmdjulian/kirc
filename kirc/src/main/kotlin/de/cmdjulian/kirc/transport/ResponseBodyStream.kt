package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RequestTimeoutException
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The response body handed out by kirc: translates I/O failures into [NetworkException] and, with a [watchdog], aborts
 * reads that block for longer than [idleTimeout] with a [RequestTimeoutException]. [abort] (the client is closed)
 * makes running and later reads fail with an [IllegalStateException]. `InterruptedException` passes unchanged.
 *
 * @param onClose called once when the stream is closed, by the caller, a timeout or [abort]
 */
internal class ResponseBodyStream(
    private val delegate: InputStream,
    private val description: String,
    private val watchdog: Watchdog?,
    private val idleTimeout: Duration?,
    private val onClose: (ResponseBodyStream) -> Unit = {},
) : InputStream(),
    Watched {
    private val timeoutNanos = idleTimeout?.toNanos() ?: Long.MAX_VALUE

    @Volatile
    private var readingSince = NOT_READING

    @Volatile
    private var timedOut = false

    @Volatile
    private var aborted = false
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
            onClose(this)
            try {
                delegate.close()
            } catch (_: IOException) {
                // the exchange is released either way
            }
        }
    }

    /** Aborts the exchange because the client is closed: a blocked read ends with an [IllegalStateException]. */
    fun abort() {
        aborted = true
        close()
    }

    override fun check(now: Long) {
        val since = readingSince
        if (since != NOT_READING && now - since > timeoutNanos && !timedOut) {
            timedOut = true
            close()
        }
    }

    private inline fun <T> io(block: () -> T): T {
        if (aborted) throw clientClosed(null)
        if (timedOut) throw timeout(null)
        readingSince = System.nanoTime().let { if (it == NOT_READING) it + 1 else it }
        try {
            val result = block()
            if (aborted) throw clientClosed(null)
            if (timedOut) throw timeout(null)
            return result
        } catch (e: IOException) {
            if (aborted) throw clientClosed(e)
            if (timedOut) throw timeout(e)
            if (closed.get()) throw NetworkException("$description: response body is closed", e)
            throw NetworkException("$description: reading the response failed: ${e.message}", e)
        } finally {
            readingSince = NOT_READING
        }
    }

    private fun clientClosed(cause: IOException?) = IllegalStateException("$description: client is closed", cause)

    private fun timeout(cause: IOException?) = RequestTimeoutException(
        "$description: no data received for ${idleTimeout?.toMillis()} ms, connection closed",
        cause,
    )

    private companion object {
        const val NOT_READING = Long.MIN_VALUE
    }
}
