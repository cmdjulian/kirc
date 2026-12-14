package de.cmdjulian.kirc.transport

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.URI
import java.time.Duration
import java.time.temporal.ChronoUnit

/** V02: a finite timeout too large for nanoseconds (`ChronoUnit.FOREVER`) means "practically none", not an overflow. */
@Timeout(60)
class HugeTimeoutTest {
    private val server = TestServer.http().apply { handler = { it.respond(200, "hello") } }
    private val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(5)).build()

    @AfterEach
    fun closeAll() {
        transport.close()
        server.close()
    }

    private fun get(settings: HttpSettings): String = HttpExecutor(transport, settings).use { http ->
        http.execute(HttpRequest("GET", server.uri("/v2/"), Headers.EMPTY, RequestBody.Empty)).use {
            it.body.readAllBytes().decodeToString()
        }
    }

    @Test
    fun `an idle timeout of FOREVER works like no idle timeout`() {
        get(HttpExecutorTest.FAST.copy(idleTimeout = ChronoUnit.FOREVER.duration)) shouldBe "hello"
    }

    @Test
    fun `a response timeout of FOREVER works like no response timeout`() {
        get(HttpExecutorTest.FAST.copy(responseTimeout = Duration.ofSeconds(Long.MAX_VALUE))) shouldBe "hello"
    }

    @Test
    fun `a response body stream with an idle timeout of FOREVER can be built and read`() {
        val stream = ResponseBodyStream("hi".byteInputStream(), "GET ${URI("http://x/")}", null, ChronoUnit.FOREVER.duration)

        stream.use { it.readAllBytes().decodeToString() } shouldBe "hi"
    }
}
