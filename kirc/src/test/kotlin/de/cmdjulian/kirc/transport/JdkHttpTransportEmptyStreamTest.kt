package de.cmdjulian.kirc.transport

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

class JdkHttpTransportEmptyStreamTest {
    @Test
    fun `a zero-length stream body is sent like any other body`() {
        TestServer.http().use { server ->
            server.handler = { exchange ->
                exchange.requestBody.readAllBytes()
                exchange.respond(201)
            }
            JdkHttpTransport.create().use { transport ->
                val body = RequestBody.Stream(0, { ByteArrayInputStream(ByteArray(0)) })
                transport.execute(HttpRequest("PUT", server.uri("/v2/repo/blobs/uploads/1"), Headers.EMPTY, body)).use {
                    it.status shouldBe 201
                }
            }
        }
    }
}
