package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.transport.respond
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * F04: completing an upload session (and deleting) is not idempotent, yet a 504 from a proxy after the registry
 * committed makes kirc re-send the PUT/DELETE. The retry gets 404 and a successful push/delete is reported as
 * [NotFoundException].
 */
@Timeout(60)
class NonIdempotentRetryTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val content = Random.nextBytes(1000)
    private val digest = Digest.of(content)
    private val blobPath = "/v2/foo/bar/blobs/$digest"
    private val blobs = ConcurrentHashMap<Digest, ByteArray>()
    private val sessions = ConcurrentHashMap.newKeySet<String>()

    @AfterEach
    fun close() = server.close()

    private fun client() = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(3)
        .build()

    @Test
    fun `a PUT committed by the registry but answered 504 by a proxy is not reported as NotFoundException`() {
        server.handler = { exchange ->
            val path = exchange.requestURI.rawPath
            when {
                exchange.requestMethod == "GET" && path == "/v2/" -> exchange.respond(200)

                exchange.requestMethod == "HEAD" && path == blobPath -> if (blobs.containsKey(digest)) {
                    exchange.respond(200, "", "Content-Length" to content.size.toString(), "Docker-Content-Digest" to "$digest")
                } else {
                    exchange.respond(404)
                }

                exchange.requestMethod == "POST" && path == "/v2/foo/bar/blobs/uploads/" -> {
                    exchange.requestBody.readAllBytes()
                    sessions += "s1"
                    exchange.respond(202, "", "Location" to "/upload/s1", "Range" to "0-0")
                }

                exchange.requestMethod == "PUT" && path == "/upload/s1" -> {
                    val body = exchange.requestBody.readAllBytes()
                    if (sessions.remove("s1")) {
                        // the registry commits the blob, but the proxy in front of it times out and answers 504
                        blobs[digest] = body
                        exchange.respond(504, "gateway timeout", "Retry-After" to "0")
                    } else {
                        exchange.json(404, """{"errors":[{"code":"BLOB_UPLOAD_UNKNOWN","message":"blob upload unknown"}]}""")
                    }
                }

                else -> exchange.respond(404)
            }
        }

        val result = runCatching { client().use { it.pushBlob(repository, BlobSource.of(content)) } }

        blobs[digest] shouldBe content // the blob is stored in the registry
        result.exceptionOrNull().let {
            if (it is NotFoundException) throw AssertionError("reported as NotFoundException: ${it.message}", it)
        }
    }

    @Test
    fun `a DELETE answered 504 after it succeeded is not reported as NotFoundException`() {
        blobs[digest] = content
        server.handler = { exchange ->
            val path = exchange.requestURI.rawPath
            when {
                exchange.requestMethod == "GET" && path == "/v2/" -> exchange.respond(200)

                exchange.requestMethod == "DELETE" && path == blobPath -> if (blobs.remove(digest) != null) {
                    exchange.respond(504, "gateway timeout", "Retry-After" to "0")
                } else {
                    exchange.json(404, """{"errors":[{"code":"BLOB_UNKNOWN","message":"blob unknown"}]}""")
                }

                else -> exchange.respond(404)
            }
        }

        val result = runCatching { client().use { it.deleteBlob(repository, digest) } }

        blobs.containsKey(digest) shouldBe false // the blob is deleted
        result.exceptionOrNull().let {
            if (it is NotFoundException) throw AssertionError("reported as NotFoundException: ${it.message}", it)
        }
    }
}
