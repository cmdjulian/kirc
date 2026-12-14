package de.cmdjulian.kirc.client

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import kotlin.random.Random

/**
 * V119: an upload response confirming `Range: 0-9223372036854775807` must not overflow the upload offset to a negative
 * value (and a raw IllegalArgumentException from the next chunk); it is a registry protocol error.
 */
@Timeout(60)
class UploadRangeOverflowTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))

    init {
        server.handler = { exchange: HttpExchange ->
            exchange.requestBody.readAllBytes()
            when ("${exchange.requestMethod} ${exchange.requestURI.rawPath}") {
                "GET /v2/" -> exchange.respond(200)
                "POST /v2/foo/bar/blobs/uploads/" -> exchange.respond(202, "", "Location" to "/upload/1", "Range" to "0-0")
                "PATCH /upload/1" -> exchange.respond(202, "", "Location" to "/upload/1", "Range" to "0-${Long.MAX_VALUE}")
                "DELETE /upload/1" -> exchange.respond(204)
                else -> exchange.respond(404)
            }
        }
    }

    @AfterEach
    fun close() {
        server.close()
    }

    @Test
    fun `a chunk confirmed up to Long MAX_VALUE fails the push with UnexpectedStatusException`() {
        val content = Random.nextBytes(3000)
        val source = BlobSource.of({ ByteArrayInputStream(content) }, content.size.toLong(), null)

        RegistryClient.builder()
            .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
            .chunkSize(1000)
            .build()
            .use { client -> shouldThrow<UnexpectedStatusException> { client.pushBlob(repository, source) } }
    }

    @Test
    fun `the upload offset of a Range ending at Long MAX_VALUE saturates instead of overflowing`() {
        Protocol.uploadOffset("0-${Long.MAX_VALUE}", 0) shouldBe Long.MAX_VALUE
    }
}
