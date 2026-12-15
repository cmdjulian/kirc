package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.NetworkException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

/**
 * W71: the JDK client throws an `IllegalArgumentException` for a response whose `Content-Length` is no number; it is a
 * protocol error of the server, so the transport throws an `IOException`, which is retried and becomes a
 * [NetworkException], not an error of the caller's arguments.
 */
@Timeout(60)
class MalformedContentLengthTest {
    private val connections = AtomicInteger()
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val transport = JdkHttpTransport.create()
    private val uri = URI("http://127.0.0.1:${server.localPort}/v2/")

    init {
        Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        connections.incrementAndGet()
                        val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (reader.readLine()?.isNotEmpty() == true) {
                            // skip the request head
                        }
                        socket.getOutputStream().write(
                            "HTTP/1.1 200 OK\r\nContent-Length: abc\r\nConnection: close\r\n\r\n".encodeToByteArray(),
                        )
                        socket.getOutputStream().flush()
                    }
                } catch (_: IOException) {
                    // closed, or the client went away
                }
            }
        }.apply { isDaemon = true }.start()
    }

    @AfterEach
    fun close() {
        transport.close()
        server.close()
    }

    @Test
    fun `the transport throws a ProtocolException for a malformed Content-Length`() {
        val error = shouldThrow<ProtocolException> { transport.execute(HttpRequest("GET", uri)) }

        error.message shouldContain "127.0.0.1"
    }

    @Test
    fun `the executor retries a malformed Content-Length and throws a NetworkException`() {
        HttpExecutor(transport, HttpExecutorTest.FAST.copy(maxAttempts = 2)).use { http ->
            shouldThrow<NetworkException> { http.execute(HttpRequest("GET", uri)) }
        }

        connections.get() shouldBe 2
    }
}
