package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.longs.shouldBeLessThan
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Reading a config blob is bounded by the size its (verified) descriptor states. */
@Timeout(60)
class ConfigBlobBoundTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val client = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(1)
        .build()

    @AfterEach
    fun close() {
        client.close()
        server.close()
    }

    @Test
    fun `a chunked config body larger than its descriptor is not downloaded in full`() {
        val config = """{"architecture":"amd64","os":"linux"}""".encodeToByteArray()
        val descriptor = Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong())
        val total = 64L * 1024 * 1024
        val sent = AtomicLong()
        server.handler = { exchange ->
            if (exchange.requestURI.rawPath == "/v2/foo/bar/blobs/${descriptor.digest}") {
                // length 0: chunked transfer encoding, no Content-Length
                exchange.sendResponseHeaders(200, 0)
                val chunk = ByteArray(64 * 1024)
                try {
                    exchange.responseBody.use { out ->
                        while (sent.get() < total) {
                            out.write(chunk)
                            sent.addAndGet(chunk.size.toLong())
                        }
                    }
                } catch (_: IOException) {
                    // client aborted, as it should once the descriptor size is exceeded
                }
            } else {
                exchange.respond(200)
            }
        }

        shouldThrowAny { RegistryReader(client, repository).config(descriptor) }

        // The descriptor says ~40 bytes and ContentReader itself reads at most MAX_SIZE + 1 (4 MiB). Allow generous
        // slack for socket buffers, but the whole 64 MiB body must not be pulled before the mismatch is raised.
        sent.get() shouldBeLessThan 16L * 1024 * 1024
    }
}
