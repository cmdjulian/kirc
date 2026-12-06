package de.cmdjulian.kirc.client

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * [RegistryClient.pushBlob] documents a [DigestMismatchException] when the source does not match its declared size.
 * The monolithic (known digest and size up to 1 MiB) and chunked paths send the source with a fixed length, so a
 * source shorter than declared fails in the transport instead.
 */
@Timeout(60)
class BlobPusherSizeMismatchTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val clients = mutableListOf<RegistryClient>()

    init {
        server.handler = { exchange: HttpExchange ->
            exchange.requestBody.readAllBytes()
            when ("${exchange.requestMethod} ${exchange.requestURI.rawPath}") {
                "GET /v2/" -> exchange.respond(200)
                "POST /v2/foo/bar/blobs/uploads/" -> exchange.respond(202, "", "Location" to "/upload/1", "Range" to "0-0")
                "PATCH /upload/1" -> exchange.respond(202, "", "Location" to "/upload/1", "Range" to "0-0")
                "PUT /upload/1" -> exchange.respond(201)
                else -> exchange.respond(404)
            }
        }
    }

    @AfterEach
    fun close() {
        clients.forEach { it.close() }
        server.close()
    }

    private fun client(configure: RegistryClient.Builder.() -> Unit = {}): RegistryClient = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .apply(configure)
        .build()
        .also { clients += it }

    @Test
    fun `a monolithic upload of a source shorter than declared is a size mismatch, read once`() {
        val content = Random.nextBytes(90)
        val opened = AtomicInteger()
        val source = BlobSource.of({
            opened.incrementAndGet()
            ByteArrayInputStream(content)
        }, 100, Digest.of(content))

        shouldThrow<DigestMismatchException> { client().pushBlob(repository, source) }.message shouldContain "size mismatch"
        opened.get() shouldBe 1
    }

    @Test
    fun `a chunked upload of a source shorter than declared is a size mismatch`() {
        val content = Random.nextBytes(90)
        val source = BlobSource.of({ ByteArrayInputStream(content) }, 100, null)

        shouldThrow<DigestMismatchException> {
            client { chunkSize(1000) }.pushBlob(repository, source)
        }.message shouldContain "size mismatch"
    }
}
