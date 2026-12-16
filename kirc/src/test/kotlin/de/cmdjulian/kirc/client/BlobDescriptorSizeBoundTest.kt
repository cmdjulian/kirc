package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** A blob download with a known descriptor size is bounded by it, not by the registry's `Content-Length`. */
@Timeout(60)
class BlobDescriptorSizeBoundTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val client = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(1)
        .build()

    private val content = ByteArray(1024) { it.toByte() }
    private val digest = Digest.of(content)
    private val sent = AtomicLong()

    @AfterEach
    fun close() {
        client.close()
        server.close()
    }

    private fun serveOversized(total: Long) {
        server.handler = { exchange ->
            if (exchange.requestURI.rawPath == "/v2/foo/bar/blobs/$digest") {
                exchange.sendResponseHeaders(200, total)
                val chunk = ByteArray(64 * 1024)
                try {
                    exchange.responseBody.use { out ->
                        while (sent.get() < total) {
                            out.write(chunk)
                            sent.addAndGet(chunk.size.toLong())
                        }
                    }
                } catch (_: IOException) {
                    // client aborted, as it should
                }
            } else {
                exchange.respond(404)
            }
        }
    }

    @Test
    fun `a Content-Length larger than the descriptor size fails before the body is downloaded`() {
        serveOversized(64L * 1024 * 1024)

        val e = shouldThrow<DigestMismatchException> {
            client.readBlob(repository, Descriptor(MediaTypes.OCI_LAYER_TAR, digest, content.size.toLong())) { it.readAllBytes() }
        }

        e.message shouldContain "size mismatch"
        sent.get() shouldBeLessThan 16L * 1024 * 1024
    }

    @Test
    fun `the stream overload fails on a Content-Length that differs from the descriptor size`() {
        serveOversized(64L * 1024 * 1024)

        shouldThrow<DigestMismatchException> {
            client.blob(repository, Descriptor(MediaTypes.OCI_LAYER_TAR, digest, content.size.toLong())).use { it.readAllBytes() }
        }

        sent.get() shouldBeLessThan 16L * 1024 * 1024
    }

    @Test
    fun `a matching Content-Length and descriptor size download normally`() {
        server.handler = { exchange ->
            exchange.sendResponseHeaders(200, content.size.toLong())
            exchange.responseBody.use { it.write(content) }
        }

        client.readBlob(repository, Descriptor(MediaTypes.OCI_LAYER_TAR, digest, content.size.toLong())) { it.readAllBytes() } shouldBe
            content
    }

    @Test
    fun `an unknown descriptor size falls back to Content-Length`() {
        server.handler = { exchange ->
            exchange.sendResponseHeaders(200, content.size.toLong())
            exchange.responseBody.use { it.write(content) }
        }

        client.readBlob(repository, Descriptor(MediaTypes.OCI_LAYER_TAR, digest, -1)) { it.readAllBytes() } shouldBe content
    }
}
