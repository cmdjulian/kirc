package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.NotFoundException
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * F40: an exception thrown by a request body's opener (e.g. a copy source's 404) must reach the caller as is, not be
 * retried as a network error and wrapped in a NetworkException.
 */
@Timeout(60)
class BodyOpenerFailureTest {
    private val server = TestServer.http()
    private val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(5)).build()
    private val http = HttpExecutor(transport, HttpExecutorTest.FAST)

    @AfterEach
    fun closeAll() {
        http.close()
        transport.close()
        server.close()
    }

    @Test
    fun `a source failure thrown while opening the request body is neither retried nor turned into a network error`() {
        server.handler = { it.respond(201) }
        val opens = AtomicInteger()
        val sourceMissing = NotFoundException("GET source blob: 404", 404)
        val body = RequestBody.stream(5) {
            opens.incrementAndGet()
            throw sourceMissing
        }
        val request = HttpRequest("PUT", server.uri("/v2/dst/blobs/uploads/1?digest=x"), Headers.EMPTY, body)

        val thrown = shouldThrowAny { http.execute(request).close() }

        thrown.shouldBeInstanceOf<NotFoundException>()
        opens.get() shouldBe 1
    }

    // S21: an IOException of the body's source is the caller's problem (a deleted file, a disk error), not a network
    // failure: it must surface as is, without retries.
    @Test
    fun `an IOException thrown while opening the request body is neither retried nor turned into a network error`() {
        server.handler = { it.respond(201) }
        val opens = AtomicInteger()
        val missing = NoSuchFileException("/blobs/gone")
        val body = RequestBody.stream(5) {
            opens.incrementAndGet()
            throw missing
        }
        val request = HttpRequest("PUT", server.uri("/v2/dst/blobs/uploads/1?digest=x"), Headers.EMPTY, body)

        val thrown = shouldThrowAny { http.execute(request).close() }

        thrown shouldBeSameInstanceAs missing
        opens.get() shouldBe 1
    }

    @Test
    fun `an IOException thrown while reading the request body is neither retried nor turned into a network error`() {
        server.handler = { it.respond(201) }
        val opens = AtomicInteger()
        val diskError = IOException("Input/output error")
        val body = RequestBody.stream(5) {
            opens.incrementAndGet()
            object : InputStream() {
                override fun read(): Int = throw diskError
            }
        }
        val request = HttpRequest("PUT", server.uri("/v2/dst/blobs/uploads/1?digest=x"), Headers.EMPTY, body)

        val thrown = shouldThrowAny { http.execute(request).close() }

        thrown shouldBeSameInstanceAs diskError
        opens.get() shouldBe 1
    }

    // V01: a socket read timeout of the source (a SocketTimeoutException is an InterruptedIOException) is no cancel:
    // it is the source's failure and must surface as is, without retries
    @Test
    fun `a SocketTimeoutException thrown while reading the request body is neither retried nor turned into a network error`() {
        server.handler = { it.respond(201) }
        val opens = AtomicInteger()
        val stalled = SocketTimeoutException("Read timed out")
        val body = RequestBody.stream(5) {
            opens.incrementAndGet()
            object : InputStream() {
                override fun read(): Int = throw stalled
            }
        }
        val request = HttpRequest("PUT", server.uri("/v2/dst/blobs/uploads/1?digest=x"), Headers.EMPTY, body)

        val thrown = shouldThrowAny { http.execute(request).close() }

        thrown shouldBeSameInstanceAs stalled
        opens.get() shouldBe 1
    }

    @Test
    fun `a request body file deleted before the upload surfaces as NoSuchFileException without retries`(@TempDir dir: Path) {
        server.handler = { it.respond(201) }
        val file = Files.write(dir.resolve("blob"), "hello".toByteArray())
        val body = RequestBody.file(file)
        Files.delete(file)
        val request = HttpRequest("PUT", server.uri("/v2/dst/blobs/uploads/1?digest=x"), Headers.EMPTY, body)

        val thrown = shouldThrowAny { http.execute(request).close() }

        thrown.shouldBeInstanceOf<NoSuchFileException>()
        // the headers may go out before the body is opened, but nothing is retried
        server.requests.size shouldBeLessThanOrEqual 1
    }

    @Test
    fun `a source IOException without response timeout is not retried either`() {
        val untimed = HttpExecutor(transport, HttpExecutorTest.FAST.copy(responseTimeout = null))
        server.handler = { it.respond(201) }
        val opens = AtomicInteger()
        val missing = NoSuchFileException("/blobs/gone")
        val body = RequestBody.stream(5) {
            opens.incrementAndGet()
            throw missing
        }
        val request = HttpRequest("PUT", server.uri("/v2/dst/blobs/uploads/1?digest=x"), Headers.EMPTY, body)

        val thrown = untimed.use { shouldThrowAny { it.execute(request).close() } }

        thrown shouldBeSameInstanceAs missing
        opens.get() shouldBe 1
    }
}
