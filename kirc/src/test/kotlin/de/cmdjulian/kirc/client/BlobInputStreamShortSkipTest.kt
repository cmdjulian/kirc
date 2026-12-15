package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.ResponseBodyStream
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * V08: a registry ignoring `Range` (200) whose body ends before the bytes to skip must fail with a [NetworkException],
 * not with the bare `EOFException` of `InputStream.skipNBytes`.
 */
class BlobInputStreamShortSkipTest {
    private fun response(body: InputStream) = HttpResponse(200, Headers.EMPTY, ResponseBodyStream(body, "blob", null, null))

    @Test
    fun `a 200 body shorter than the requested start fails with a NetworkException`() {
        val stream = BlobInputStream("GET blob", start = 2000, end = null, maxResumes = 2) {
            response(ByteArray(1000).inputStream())
        }

        val error = shouldThrow<NetworkException> { stream.connect() }

        error.message shouldContain "GET blob"
    }

    @Test
    fun `a resumed 200 body shorter than what was already read fails with a NetworkException`() {
        val opens = AtomicInteger()
        val stream = BlobInputStream("GET blob", start = 0, end = null, maxResumes = 1) {
            when (opens.incrementAndGet()) {
                1 -> response(
                    object : InputStream() {
                        private var sent = 0

                        override fun read(): Int = if (sent++ < 5) 'x'.code else throw IOException("connection reset")
                    },
                )

                else -> response(ByteArray(3).inputStream())
            }
        }

        stream.connect().use { blob ->
            shouldThrow<NetworkException> { blob.readAllBytes() }
        }
        opens.get() shouldBe 2
    }
}
