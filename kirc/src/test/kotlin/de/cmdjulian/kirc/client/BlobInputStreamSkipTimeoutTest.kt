package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.ResponseBodyStream
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

class BlobInputStreamSkipTimeoutTest {
    /**
     * A body of [size] bytes (byte `i` is `i % 251`) arriving in small pieces: every read moves [clock] forward by
     * [stepNanos] and lets the watchdog check [watched], like a slow but steady connection.
     */
    private class TricklingBody(private val size: Int, private val clock: AtomicLong, private val stepNanos: Long) : InputStream() {
        lateinit var watched: ResponseBodyStream
        private var position = 0

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= size) return -1
            watched.check(clock.addAndGet(stepNanos))
            val n = minOf(len, size - position, 1024)
            repeat(n) { b[off + it] = ((position + it) % 251).toByte() }
            position += n
            return n
        }
    }

    @Test
    fun `skipping the prefix of a registry ignoring Range does not count as one idle read`() {
        val clock = AtomicLong()
        val idleTimeout = Duration.ofSeconds(1)
        val size = 1024 * 1024 + 100
        val offset = 1024 * 1024
        // each 1 KiB piece takes 10 ms, so the 1 MiB prefix takes ~10 s while no single read comes near the timeout
        val step = Duration.ofMillis(10).toNanos()
        val stream = BlobInputStream("blob", start = offset.toLong(), end = null, maxResumes = 2) {
            val delegate = TricklingBody(size, clock, step)
            val body = ResponseBodyStream(delegate, "blob", watchdog = null, idleTimeout = idleTimeout, nanoTime = clock::get)
            delegate.watched = body
            HttpResponse(200, Headers.EMPTY, body)
        }

        val rest = stream.connect().use { it.readAllBytes() }

        rest.size shouldBe size - offset
        rest.toList() shouldBe List(size - offset) { ((offset + it) % 251).toByte() }
    }
}
