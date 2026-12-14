package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * V77: cancelling `kirc inspect` (Ctrl+C, SIGTERM) while it fetches the optional parts of the result (tags, the
 * top-level manifest, attestations) must stop the command, not fall back to empty values and print a complete-looking
 * result after the user cancelled.
 */
@Timeout(60)
class InspectCancellationTest {
    /** A registry with one image `app:latest` whose tag listing hangs until [release]d. */
    private class StalledTagsRegistry : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        private val config = ImageConfig(architecture = "amd64", os = "linux", config = ContainerConfig()).encode()
        private val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
            emptyList(),
        ).encode()
        val tagsRequested = CountDownLatch(1)
        private val release = CountDownLatch(1)

        private val proxy = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

        val authority: String get() = "127.0.0.1:${proxy.localPort}"

        init {
            server.executor = Executors.newVirtualThreadPerTaskExecutor()
            server.createContext("/") { exchange -> exchange.use { handle(it) } }
            server.start()
            Thread.startVirtualThread {
                while (!proxy.isClosed) {
                    val client = runCatching { proxy.accept() }.getOrNull() ?: break
                    Thread.startVirtualThread { forwardPlainHttp(client) }
                }
            }
        }

        /** Rejects the TLS ClientHello (0x16) at once, so kirc falls back to `http://` without waiting for a timeout. */
        private fun forwardPlainHttp(client: Socket) {
            client.use { c ->
                val cin = c.getInputStream()
                val first = cin.read()
                if (first < 0 || first == 0x16) return
                Socket(InetAddress.getLoopbackAddress(), server.address.port).use { upstream ->
                    val uout = upstream.getOutputStream()
                    uout.write(first)
                    uout.flush()
                    val forward = Thread.startVirtualThread {
                        val _ = runCatching { cin.transferTo(uout) }
                        val _ = runCatching { upstream.shutdownOutput() }
                    }
                    val _ = runCatching { upstream.getInputStream().transferTo(c.getOutputStream()) }
                    val _ = runCatching { c.shutdownOutput() }
                    forward.join(1000)
                }
            }
        }

        private fun handle(exchange: HttpExchange) {
            val path = exchange.requestURI.rawPath
            when {
                path == "/v2/" || path == "/v2" -> exchange.send(200, ByteArray(0), "application/json")

                path.endsWith("/tags/list") -> {
                    tagsRequested.countDown()
                    release.await(30, TimeUnit.SECONDS)
                    exchange.send(200, """{"name":"app","tags":["latest"]}""".encodeToByteArray(), "application/json")
                }

                "/manifests/" in path -> exchange.send(200, manifest, MediaTypes.OCI_MANIFEST, Digest.of(manifest))

                path.endsWith("/blobs/${Digest.of(config)}") -> exchange.send(200, config, "application/octet-stream")

                else -> exchange.sendResponseHeaders(404, -1)
            }
        }

        private fun HttpExchange.send(status: Int, body: ByteArray, contentType: String, digest: Digest? = null) {
            responseHeaders.add("Content-Type", contentType)
            digest?.let { responseHeaders.add("Docker-Content-Digest", it.toString()) }
            if (requestMethod == "HEAD") {
                responseHeaders.add("Content-Length", body.size.toString())
                sendResponseHeaders(status, -1)
            } else {
                sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
                responseBody.write(body)
            }
        }

        override fun close() {
            release.countDown()
            proxy.close()
            server.stop(0)
        }
    }

    @Test
    fun `cancelling inspect while it lists the tags prints no result`(): Unit = runBlocking {
        val stdout = ByteArrayOutputStream()
        val previous = System.out
        StalledTagsRegistry().use { registry ->
            System.setOut(PrintStream(stdout, true, Charsets.UTF_8))
            try {
                val job = launch(Dispatchers.Default) {
                    InspectCommand().parse(listOf("--json", "${registry.authority}/app:latest"))
                }
                withContext(Dispatchers.IO) { registry.tagsRequested.await(20, TimeUnit.SECONDS) }.shouldBeTrue()

                job.cancel()
                withTimeout(20.seconds) { job.join() }

                job.isCancelled.shouldBeTrue()
            } finally {
                System.setOut(previous)
            }
        }
        withClue("stdout after the cancel") { stdout.toString(Charsets.UTF_8) shouldBe "" }
    }
}
