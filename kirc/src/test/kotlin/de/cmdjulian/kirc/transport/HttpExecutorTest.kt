package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircVersion
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RateLimitedException
import de.cmdjulian.kirc.RequestTimeoutException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.model.ErrorCode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.io.InputStream
import java.net.ServerSocket
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Protocol tests of redirects, retries, timeouts and error mapping against a mock registry. */
@Timeout(60)
class HttpExecutorTest {
    private val closeables = ArrayList<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    private val server = TestServer.http().closeLater()
    private val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(5)).build().closeLater()

    private fun executor(settings: HttpSettings = FAST) = HttpExecutor(transport, settings).closeLater()

    private val http by lazy { executor() }

    @AfterEach
    fun closeAll() {
        closeables.asReversed().forEach { it.close() }
    }

    private fun get(path: String) = HttpRequest("GET", server.uri(path))

    @Test
    fun `sends the kirc User-Agent`() {
        server.handler = { it.respond(200) }

        http.execute(get("/v2/")).close()

        assertThat(server.requests.single().headers["User-Agent"]).isEqualTo(KircVersion.USER_AGENT)
    }

    // --- redirects ---

    @Test
    fun `follows a relative redirect on the same host and keeps Authorization`() {
        server.handler = { exchange ->
            when (exchange.requestURI.path) {
                "/v2/a/blobs/x" -> exchange.respond(307, "", "Location" to "../../b/blobs/y?sig=1")
                else -> exchange.respond(200, "blob")
            }
        }
        val request = get("/v2/a/blobs/x").withHeaders(Headers.of("Authorization", "Bearer secret"))

        http.execute(request).use { response ->
            assertThat(response.status).isEqualTo(200)
            assertThat(response.body.readAllBytes().decodeToString()).isEqualTo("blob")
        }

        assertThat(server.requests.map { it.uri.toString() }).containsExactly("/v2/a/blobs/x", "/v2/b/blobs/y?sig=1")
        assertThat(server.requests.map { it.headers["Authorization"] }).containsOnly("Bearer secret")
    }

    @Test
    fun `drops Authorization on a redirect to another host`() {
        val cdn = TestServer.http().closeLater()
        cdn.handler = { it.respond(200, "from cdn") }
        // localhost and 127.0.0.1 are different hosts for the Authorization rule
        server.handler = { it.respond(302, "", "Location" to "http://localhost:${cdn.port}/blob?sig=abc") }
        val request = get("/v2/a/blobs/x").withHeaders(Headers.of("Authorization", "Bearer secret", "Accept", "*/*"))

        http.execute(request).use { assertThat(it.body.readAllBytes().decodeToString()).isEqualTo("from cdn") }

        assertThat(server.requests.single().headers["Authorization"]).isEqualTo("Bearer secret")
        val atCdn = cdn.requests.single()
        assertThat(atCdn.headers["Authorization"]).isNull()
        assertThat(atCdn.headers["Accept"]).isEqualTo("*/*")
        assertThat(atCdn.headers["User-Agent"]).isEqualTo(KircVersion.USER_AGENT)
    }

    @Test
    fun `drops Authorization on a redirect to another port or scheme`() {
        val other = TestServer.http().closeLater()
        other.handler = { it.respond(200) }
        server.handler = { it.respond(307, "", "Location" to "${other.base}/x") }

        http.execute(get("/v2/").withHeaders(Headers.of("Authorization", "Basic x"))).close()

        assertThat(other.requests.single().headers["Authorization"]).isNull()
    }

    @Test
    fun `like Go, Authorization is sent again when a redirect chain returns to the original host`() {
        val cdn = TestServer.http().closeLater()
        cdn.handler = { it.respond(307, "", "Location" to server.uri("/final").toString()) }
        server.handler = { exchange ->
            if (exchange.requestURI.path == "/final") exchange.respond(200) else exchange.respond(307, "", "Location" to "http://localhost:${cdn.port}/hop")
        }

        http.execute(get("/v2/start").withHeaders(Headers.of("Authorization", "Basic x"))).close()

        assertThat(server.requests.map { it.headers["Authorization"] }).containsExactly("Basic x", "Basic x")
    }

    @Test
    fun `303 continues as GET without body, 307 keeps method and body`() {
        val bodies = ArrayList<String>()
        server.handler = { exchange ->
            synchronized(bodies) { bodies += exchange.requestBody.readAllBytes().decodeToString() }
            when (exchange.requestURI.path) {
                "/see-other" -> exchange.respond(303, "", "Location" to "/done")
                "/temporary" -> exchange.respond(307, "", "Location" to "/done")
                else -> exchange.respond(200)
            }
        }
        val body = RequestBody.Bytes("payload".encodeToByteArray(), "text/plain")

        http.execute(HttpRequest("POST", server.uri("/see-other"), Headers.EMPTY, body)).close()
        http.execute(HttpRequest("PUT", server.uri("/temporary"), Headers.EMPTY, body)).close()

        assertThat(server.requests.map { "${it.method} ${it.path}" }).containsExactly("POST /see-other", "GET /done", "PUT /temporary", "PUT /done")
        assertThat(bodies).containsExactly("payload", "", "payload", "payload")
    }

    @Test
    fun `stops after 10 redirects`() {
        server.handler = { it.respond(302, "", "Location" to "/loop") }

        assertThatThrownBy { http.execute(get("/loop")) }
            .isInstanceOf(UnexpectedStatusException::class.java)
            .hasMessageContaining("10 redirects")
        assertThat(server.requests).hasSize(11)
    }

    @Test
    fun `a redirect without Location is returned as is`() {
        server.handler = { it.respond(302) }

        http.execute(get("/x")).use { assertThat(it.status).isEqualTo(302) }
    }

    @Test
    fun `an unusable redirect location is a NetworkException`() {
        server.handler = { exchange ->
            when (exchange.requestURI.path) {
                "/underscore" -> exchange.respond(302, "", "Location" to "http://my_bucket.s3.example.com/x")
                "/ftp" -> exchange.respond(302, "", "Location" to "ftp://example.com/x")
                else -> exchange.respond(302, "", "Location" to "http://exa mple.com/x")
            }
        }

        for (path in listOf("/underscore", "/ftp", "/syntax")) {
            assertThatThrownBy { http.execute(get(path)) }.isInstanceOf(NetworkException::class.java)
        }
        // the redirect responses were released, so the connection still works
        server.handler = { it.respond(200) }
        http.execute(get("/ok")).use { assertThat(it.status).isEqualTo(200) }
    }

    // --- retries ---

    @Test
    fun `retries 503 and 429 honoring Retry-After`() {
        val calls = AtomicInteger()
        server.handler = { exchange ->
            when (calls.incrementAndGet()) {
                1 -> exchange.respond(503, "busy", "Retry-After" to "0")
                2 -> exchange.respond(429, "slow down", "Retry-After" to "1")
                else -> exchange.respond(200, "ok")
            }
        }
        val started = System.nanoTime()

        http.execute(get("/v2/")).use { assertThat(it.body.readAllBytes().decodeToString()).isEqualTo("ok") }

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(900))
        assertThat(server.requests).hasSize(3)
    }

    @Test
    fun `retries 502 and 504 with backoff, then returns the last response`() {
        server.handler = { it.respond(if (server.requests.size % 2 == 0) 502 else 504) }

        http.execute(get("/v2/")).use { assertThat(it.status).isIn(502, 504) }

        assertThat(server.requests).hasSize(FAST.maxAttempts)
    }

    @Test
    fun `a Retry-After longer than allowed returns the response`() {
        server.handler = { it.respond(429, "", "Retry-After" to "3600") }

        http.execute(get("/v2/")).use { assertThat(it.status).isEqualTo(429) }

        assertThat(server.requests).hasSize(1)
    }

    @Test
    fun `a Retry-After HTTP date is honored`() {
        assertThat(HttpExecutor.retryAfter(Headers.of("Retry-After", "Wed, 21 Oct 2015 07:28:00 GMT"))).isEqualTo(Duration.ZERO)
        assertThat(HttpExecutor.retryAfter(Headers.of("Retry-After", "120"))).isEqualTo(Duration.ofSeconds(120))
        assertThat(HttpExecutor.retryAfter(Headers.of("Retry-After", "soon"))).isNull()
        assertThat(HttpExecutor.retryAfter(Headers.of("Retry-After", "-1"))).isNull()
    }

    @Test
    fun `non-idempotent requests are not retried`() {
        server.handler = { it.respond(503) }

        http.execute(HttpRequest("POST", server.uri("/v2/a/blobs/uploads/"))).use { assertThat(it.status).isEqualTo(503) }
        http.execute(HttpRequest("PATCH", server.uri("/v2/a/blobs/uploads/1"), Headers.EMPTY, RequestBody.Bytes(byteArrayOf(1)))).close()

        assertThat(server.requests).hasSize(2)
    }

    @Test
    fun `idempotent requests with replayable bodies are retried with the whole body`() {
        val bodies = ArrayList<String>()
        server.handler = { exchange ->
            synchronized(bodies) { bodies += exchange.requestBody.readAllBytes().decodeToString() }
            exchange.respond(if (bodies.size == 1) 503 else 201)
        }
        val opened = AtomicInteger()
        val body = RequestBody.Stream(null, { opened.incrementAndGet(); "streamed".byteInputStream() })

        http.execute(HttpRequest("PUT", server.uri("/v2/a/manifests/latest"), Headers.EMPTY, body)).use {
            assertThat(it.status).isEqualTo(201)
        }

        assertThat(bodies).containsExactly("streamed", "streamed")
        assertThat(opened.get()).isEqualTo(2)
    }

    @Test
    fun `connection failures are retried, then a NetworkException`() {
        val port = ServerSocket(0).use { it.localPort }
        val started = System.nanoTime()

        assertThatThrownBy { http.execute(HttpRequest("GET", URI("http://127.0.0.1:$port/v2/"))) }
            .isInstanceOf(NetworkException::class.java)
            .hasMessageContaining("127.0.0.1:$port")

        // two backoffs passed between the three attempts
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(FAST.initialBackoff)
    }

    // --- error mapping ---

    @Test
    fun `OCI error bodies map to the matching exception with their error codes`() {
        fun errors(code: String) = """{"errors":[{"code":"$code","message":"msg $code","detail":{"name":"x"}}]}"""
        server.handler = { exchange ->
            when (exchange.requestURI.path) {
                "/401" -> exchange.json(401, errors("UNAUTHORIZED"))
                "/403" -> exchange.json(403, errors("DENIED"))
                "/404" -> exchange.json(404, errors("MANIFEST_UNKNOWN"))
                "/429" -> exchange.json(429, errors("TOOMANYREQUESTS"), "Retry-After" to "3600")
                "/500" -> exchange.json(500, errors("UNKNOWN"))
                else -> exchange.respond(400, "plain\ntext")
            }
        }
        val noRetries = executor(FAST.copy(maxAttempts = 1))

        fun sendTo(path: String) = catchThrowable { noRetries.send(get(path)).close() }

        assertThat(sendTo("/401")).isInstanceOf(UnauthorizedException::class.java)
            .extracting { (it as UnauthorizedException).errorCodes }.isEqualTo(listOf(ErrorCode.UNAUTHORIZED))
        assertThat(sendTo("/403")).isInstanceOf(DeniedException::class.java)
            .extracting { (it as DeniedException).errorCodes }.isEqualTo(listOf(ErrorCode.DENIED))
        val notFound = sendTo("/404") as NotFoundException
        assertThat(notFound.statusCode).isEqualTo(404)
        assertThat(notFound.errorCodes).containsExactly(ErrorCode.MANIFEST_UNKNOWN)
        assertThat(notFound.errors.single().message).isEqualTo("msg MANIFEST_UNKNOWN")
        assertThat(notFound.message).contains("GET").contains("/404").contains("MANIFEST_UNKNOWN")
        val limited = sendTo("/429") as RateLimitedException
        assertThat(limited.retryAfter).isEqualTo(Duration.ofHours(1))
        assertThat(limited.errorCodes).containsExactly(ErrorCode.TOOMANYREQUESTS)
        val unknown = sendTo("/500") as UnexpectedStatusException
        assertThat(unknown.statusCode).isEqualTo(500)
        assertThat(unknown.errorCodes).containsExactly(ErrorCode.UNKNOWN)
        val plain = sendTo("/400") as UnexpectedStatusException
        assertThat(plain.statusCode).isEqualTo(400)
        assertThat(plain.errors).isEmpty()
        assertThat(plain.message).contains("plain text")
    }

    @Test
    fun `error bodies are read only up to the limit`() {
        val size = 64L * 1024 * 1024
        val written = AtomicInteger()
        server.handler = { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(500, size)
            val chunk = ByteArray(64 * 1024) { 'x'.code.toByte() }
            exchange.responseBody.use { out ->
                out.write("""{"errors":[{"code":"UNKNOWN","message":"""".encodeToByteArray())
                repeat((size / chunk.size).toInt() - 1) {
                    out.write(chunk)
                    written.incrementAndGet()
                }
            }
        }
        val capped = executor(FAST.copy(maxAttempts = 1, errorBodyLimit = 1024))

        val error = catchThrowable { capped.send(get("/v2/")).close() } as UnexpectedStatusException

        assertThat(error.statusCode).isEqualTo(500)
        assertThat(error.errors).isEmpty() // the truncated JSON is not parsed
        assertThat(error.message!!.length).isLessThan(400)
        Thread.sleep(200)
        assertThat(written.get().toLong() * 64 * 1024).isLessThan(size / 2)
    }

    // --- timeouts and interrupts ---

    @Test
    fun `a stalled response body times out with RequestTimeoutException and closes the connection`() {
        val serverSawClose = CountDownLatch(1)
        server.handler = { exchange ->
            exchange.sendResponseHeaders(200, 1024 * 1024)
            exchange.responseBody.write(ByteArray(1024))
            exchange.responseBody.flush()
            try {
                // keep writing slowly after the stall, which fails once the client closed the connection
                Thread.sleep(3_000)
                repeat(1024) { exchange.responseBody.write(ByteArray(1024)); exchange.responseBody.flush() }
            } catch (_: IOException) {
                serverSawClose.countDown()
            }
        }
        val idle = executor(FAST.copy(idleTimeout = Duration.ofMillis(300)))
        val started = System.nanoTime()

        idle.execute(get("/v2/a/blobs/x")).use { response ->
            assertThatThrownBy { response.body.readAllBytes() }
                .isInstanceOf(RequestTimeoutException::class.java)
                .hasMessageContaining("no data received")
            assertThatThrownBy { response.body.read() }.isInstanceOf(RequestTimeoutException::class.java)
        }

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(2_500))
        assertThat(serverSawClose.await(10, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun `a slow but steady body does not time out`() {
        server.handler = { exchange ->
            exchange.sendResponseHeaders(200, 20)
            exchange.responseBody.use { out -> repeat(20) { out.write(it); out.flush(); Thread.sleep(100) } }
        }
        // 2 s in all, longer than the timeout, but each gap a tenth of it, so a slow CI runner cannot stretch one past it
        val idle = executor(FAST.copy(idleTimeout = Duration.ofSeconds(1)))

        idle.execute(get("/x")).use { assertThat(it.body.readAllBytes()).hasSize(20) }
    }

    @Test
    fun `a server that never answers times out with RequestTimeoutException`() {
        val release = CountDownLatch(1)
        server.handler = { release.await(20, TimeUnit.SECONDS) }
        val waiting = executor(FAST.copy(responseTimeout = Duration.ofMillis(300)))
        val started = System.nanoTime()

        try {
            assertThatThrownBy { waiting.execute(get("/v2/")) }
                .isInstanceOf(RequestTimeoutException::class.java)
                .hasMessageContaining("no response within 300 ms")
            assertThat(Thread.currentThread().isInterrupted).isFalse()
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3))
            assertThat(server.requests).hasSize(1) // not retried
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a slowly sent request body does not hit the response timeout`() {
        server.handler = { exchange ->
            exchange.requestBody.readAllBytes()
            exchange.respond(201)
        }
        // 2 s of body, longer than the timeout, but each gap a tenth of it, so a slow CI runner cannot stretch one past it
        val waiting = executor(FAST.copy(responseTimeout = Duration.ofSeconds(1)))
        val body = RequestBody.Stream(null, {
            object : InputStream() {
                var sent = 0

                override fun read(): Int = throw UnsupportedOperationException()

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (sent == 20) return -1
                    Thread.sleep(100)
                    b[off] = sent++.toByte()
                    return 1
                }
            }
        })

        waiting.execute(HttpRequest("PATCH", server.uri("/v2/a/blobs/uploads/1"), Headers.EMPTY, body)).use {
            assertThat(it.status).isEqualTo(201)
        }
    }

    @Test
    fun `interrupting a thread waiting for the response throws InterruptedException`() {
        val release = CountDownLatch(1)
        server.handler = { release.await(20, TimeUnit.SECONDS) }
        val failure = AtomicReference<Throwable>()
        val thread = Thread.ofVirtual().start {
            try {
                http.execute(get("/v2/")).close()
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        try {
            awaitRequests(1)
            thread.interrupt()
            thread.join(10_000)
            assertThat(failure.get()).isInstanceOf(InterruptedException::class.java)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `interrupting a thread reading the body through the executor throws InterruptedException`() {
        val release = CountDownLatch(1)
        server.handler = { exchange ->
            exchange.sendResponseHeaders(200, 2048)
            exchange.responseBody.write(ByteArray(1024))
            exchange.responseBody.flush()
            release.await(20, TimeUnit.SECONDS)
        }
        val failure = AtomicReference<Throwable>()
        val reading = CountDownLatch(1)
        val thread = Thread.ofVirtual().start {
            try {
                http.execute(get("/v2/a/blobs/x")).use { response ->
                    response.body.readNBytes(1024)
                    reading.countDown()
                    response.body.readAllBytes()
                }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        try {
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue()
            Thread.sleep(100)
            thread.interrupt()
            thread.join(10_000)
            assertThat(failure.get()).isInstanceOf(InterruptedException::class.java)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `reading a closed body is a NetworkException`() {
        server.handler = { it.respond(200, "x".repeat(100_000)) }

        val response = http.execute(get("/x"))
        response.close()

        assertThatThrownBy { response.body.read() }.isInstanceOf(NetworkException::class.java)
    }

    @Test
    fun `invalid settings are rejected`() {
        assertThatThrownBy { HttpSettings(maxAttempts = 0) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { HttpSettings(idleTimeout = Duration.ZERO) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { HttpSettings(responseTimeout = Duration.ofSeconds(-1)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun awaitRequests(count: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (server.requests.size < count && System.nanoTime() < deadline) Thread.sleep(10)
        assertThat(server.requests).hasSizeGreaterThanOrEqualTo(count)
    }

    companion object {
        /** Settings with short delays, so retries do not slow the tests down. */
        internal val FAST = HttpSettings(
            initialBackoff = Duration.ofMillis(20),
            maxBackoff = Duration.ofMillis(50),
            maxRetryAfter = Duration.ofSeconds(2),
        )

        fun catchThrowable(block: () -> Unit): Throwable =
            org.assertj.core.api.Assertions.catchThrowable(block) ?: throw AssertionError("expected an exception")
    }
}
