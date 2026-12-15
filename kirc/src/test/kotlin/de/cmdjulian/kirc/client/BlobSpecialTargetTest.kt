package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * W01: like an export (V135), a blob downloaded to a target that exists and is no regular file (a pipe such as
 * `/dev/fd/63`, `/dev/stdout`, `/dev/null`) is written directly into it: a temporary file next to it would be created
 * in `/dev` or `/dev/fd` and renamed over the pipe or device node.
 */
@Timeout(30, unit = TimeUnit.SECONDS)
class BlobSpecialTargetTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val client = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(1)
        .build()
    private val content = Random.nextBytes(100_000)
    private val digest = Digest.of(content)

    @TempDir
    lateinit var directory: Path

    @AfterEach
    fun close() {
        client.close()
        server.close()
    }

    private fun fifo(): Path {
        assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val fifo = directory.resolve("pipe")
        val mkfifo = runCatching { ProcessBuilder("mkfifo", fifo.toString()).inheritIO().start().waitFor() }.getOrNull()
        assumeTrue(mkfifo == 0, "mkfifo not available")
        return fifo
    }

    /** Reads [fifo] in the background; daemon thread, as opening a pipe blocks until a writer opens it. */
    private fun reader(fifo: Path): CompletableFuture<ByteArray> {
        val result = CompletableFuture<ByteArray>()
        Thread {
            result.complete(runCatching { Files.readAllBytes(fifo) }.getOrElse { ByteArray(0) })
        }.apply { isDaemon = true }.start()
        return result
    }

    @Test
    fun `a blob downloaded to a named pipe is written into the pipe, which is kept`() {
        server.handler = { exchange ->
            if (exchange.requestURI.rawPath == "/v2/foo/bar/blobs/$digest") exchange.respond(200, content) else exchange.respond(200)
        }
        val fifo = fifo()
        val read = reader(fifo)

        client.blob(repository, digest, fifo) shouldBe content.size.toLong()

        Files.isRegularFile(fifo) shouldBe false
        read.get(10, TimeUnit.SECONDS) shouldBe content
        Files.list(directory).use { it.toList() } shouldBe listOf(fifo)
    }
}
