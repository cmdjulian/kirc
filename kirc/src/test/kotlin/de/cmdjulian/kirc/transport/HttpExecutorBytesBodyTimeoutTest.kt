package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.transport.HttpExecutorTest.Companion.FAST
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration

/**
 * [HttpSettings.responseTimeout] counts from the last progress of the request body. For a [RequestBody.Bytes] body
 * (e.g. a whole in-memory chunk from `BlobSource.of(bytes)`), the upload progress is never reported, so the timeout
 * fires while bytes are still flowing.
 */
@Timeout(60)
class HttpExecutorBytesBodyTimeoutTest {
    private val closeables = ArrayList<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    private val server = TestServer.http().closeLater()
    private val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(5)).build().closeLater()

    @AfterEach
    fun closeAll() {
        closeables.asReversed().forEach { it.close() }
    }

    @Test
    fun `a slowly sent in-memory request body does not hit the response timeout`() {
        // The server drains the body slowly (a slow uplink): 1 MiB every 100 ms, so ~3 s for 32 MiB, far beyond the
        // 1 s response timeout, but each gap is only a tenth of it. Socket buffers are much smaller than the body,
        // so the client keeps sending the whole time.
        server.handler = { exchange ->
            val input = exchange.requestBody
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.readNBytes(buffer, 0, buffer.size)
                if (n <= 0) break
                Thread.sleep(100)
            }
            exchange.respond(201)
        }
        val executor = HttpExecutor(transport, FAST.copy(responseTimeout = Duration.ofSeconds(1))).closeLater()
        val body = RequestBody.Bytes(ByteArray(32 shl 20))

        executor.execute(HttpRequest("PATCH", server.uri("/v2/a/blobs/uploads/1"), Headers.EMPTY, body)).use {
            it.status shouldBe 201
        }
    }
}
