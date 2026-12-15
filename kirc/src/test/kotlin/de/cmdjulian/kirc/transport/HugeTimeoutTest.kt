package de.cmdjulian.kirc.transport

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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

    /**
     * Fills the accept queue of [server] (backlog 1) with connections, so a further connect waits: the SYN is dropped.
     * Returns the queued connections, or `null` if no connect waits on this system.
     */
    private fun fillAcceptQueue(server: ServerSocket): List<Socket>? {
        val queued = ArrayList<Socket>()
        repeat(16) {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(server.inetAddress, server.localPort), 200)
                queued += socket
            } catch (_: SocketTimeoutException) {
                socket.close()
                return queued
            }
        }
        queued.forEach { it.close() }
        return null
    }

    @Test
    fun `a connect timeout of FOREVER works like no connect timeout`() {
        // W70: the JDK client fails a connect that does not finish at once with "long overflow" for such a timeout.
        // A loopback server whose accept queue is full drops the SYN, so the connect waits and its timer really runs.
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { full ->
            val queued = fillAcceptQueue(full)
            assumeTrue(queued != null, "the accept queue does not make a connect wait on this system")
            val uri = URI("http://${loopback.hostAddress}:${full.localPort}/v2/")
            val forever = JdkHttpTransport.builder().connectTimeout(ChronoUnit.FOREVER.duration).build()
            val result = CompletableFuture<Throwable?>()
            val caller = Thread.ofVirtual().start {
                result.complete(runCatching { forever.execute(HttpRequest("GET", uri)).close() }.exceptionOrNull())
            }
            try {
                // still connecting: no immediate failure
                runCatching { result.get(1, TimeUnit.SECONDS) }.getOrNull()?.let { throw AssertionError("connect failed: $it", it) }
                result.isDone.shouldBeFalse()
            } finally {
                caller.interrupt()
                forever.close()
                queued?.forEach { it.close() }
            }
        }
    }
}
