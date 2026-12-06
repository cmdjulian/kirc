package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.NotFoundException
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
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
}
