package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpResponse
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BlobInputStreamCloseTest {
    /** A body whose read blocks until it is closed, then fails like ResponseBodyStream does. */
    private class BlockingBody(private val reading: CountDownLatch) : InputStream() {
        private val closedLatch = CountDownLatch(1)

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reading.countDown()
            closedLatch.await()
            throw NetworkException("response body is closed")
        }

        override fun close() = closedLatch.countDown()
    }

    private class TrackingBody : ByteArrayInputStream(ByteArray(16) { 1 }) {
        val closed = AtomicBoolean()

        override fun close() = closed.set(true)
    }

    @Test
    fun `closing the stream from another thread does not open a new range request that is never closed`() {
        val reading = CountDownLatch(1)
        val opens = AtomicInteger()
        val reopened = CopyOnWriteArrayList<TrackingBody>()
        val stream = BlobInputStream("blob", start = 0, end = null, maxResumes = 3) { offset ->
            if (opens.getAndIncrement() == 0) {
                HttpResponse(200, Headers.EMPTY, BlockingBody(reading))
            } else {
                val body = TrackingBody()
                reopened += body
                HttpResponse(206, Headers.of("Content-Range", "bytes $offset-15/16"), body)
            }
        }.connect()

        val done = CountDownLatch(1)
        val reader = Thread.ofVirtual().start {
            try {
                stream.read(ByteArray(8), 0, 8)
            } catch (_: Exception) {
                // an abort is expected to surface as an error
            } finally {
                done.countDown()
            }
        }
        reading.await(10, TimeUnit.SECONDS) shouldBe true
        stream.close()
        done.await(10, TimeUnit.SECONDS) shouldBe true
        reader.join()

        // after close() no response opened for a resume may stay open (ideally none is opened at all)
        reopened.count { !it.closed.get() } shouldBe 0
        opens.get() shouldBe 1
    }
}
