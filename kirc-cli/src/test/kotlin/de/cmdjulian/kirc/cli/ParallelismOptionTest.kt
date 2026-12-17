package de.cmdjulian.kirc.cli

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.cli.service.KircConfig
import de.cmdjulian.kirc.cli.service.KircConfigStore
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ParallelismOptionTest {
    @Test
    fun `copy -j above the library default of 5 runs that many blob transfers at once`(@TempDir dir: Path): Unit = runBlocking {
        val layers = (1..6).map { "layer-$it".encodeToByteArray() }
        val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":[]}}""".encodeToByteArray()
        val blobs = (layers + listOf(config)).associateBy { Digest.of(it).toString() }
        val layout = writeLayout(dir.resolve("layout"), layers, config)

        // every blob HEAD waits until all 7 blobs are being checked at once: only a client that honours -j 7 gets there
        val allArrived = CountDownLatch(blobs.size)
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = Executors.newCachedThreadPool()
        val manifests = ConcurrentHashMap<String, ByteArray>()
        server.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.rawPath
                when {
                    path == "/v2/" || path == "/v2" -> it.send(200)

                    "/blobs/" in path && it.requestMethod == "HEAD" -> {
                        val bytes = blobs[path.substringAfter("/blobs/")]
                        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                        allArrived.countDown()
                        val all = allArrived.await(5, TimeUnit.SECONDS)
                        inFlight.decrementAndGet()
                        if (all && bytes != null) it.send(200, length = bytes.size) else it.send(500)
                    }

                    "/manifests/" in path && it.requestMethod == "PUT" -> {
                        val bytes = it.requestBody.readAllBytes()
                        manifests[path] = bytes
                        it.responseHeaders.add("Docker-Content-Digest", Digest.of(bytes).toString())
                        it.send(201)
                    }

                    else -> it.send(404)
                }
            }
        }
        server.start()
        try {
            val authority = "127.0.0.1:${server.address.port}"
            val cfg = dir.resolve("config.json")
            KircConfigStore.save(KircConfig(parallelism = 7), cfg)
            runKirc("--config-file", cfg.toString(), "copy", "-q", "oci:$layout", "$authority/app:latest")

            maxInFlight.get() shouldBe blobs.size
            manifests.keys shouldBe setOf("/v2/app/manifests/latest")
        } finally {
            server.stop(0)
            (server.executor as ExecutorService).shutdownNow()
        }
    }

    private fun writeLayout(layout: Path, layers: List<ByteArray>, config: ByteArray): Path {
        val blobDir = Files.createDirectories(layout.resolve("blobs/sha256"))
        fun blob(bytes: ByteArray): Digest = Digest.of(bytes).also { Files.write(blobDir.resolve(it.hex), bytes) }
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor(MediaTypes.OCI_CONFIG, blob(config), config.size.toLong()),
            layers.map { Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, blob(it), it.size.toLong()) },
        ).encode()
        val manifestDigest = blob(manifest)
        val index = ImageIndex(
            MediaTypes.OCI_INDEX,
            listOf(Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifest.size.toLong())),
        ).encode()
        Files.write(layout.resolve("index.json"), index)
        Files.writeString(layout.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        return layout
    }

    private fun HttpExchange.send(status: Int, length: Int = 0) {
        if (length > 0) responseHeaders.add("Content-Length", length.toString())
        sendResponseHeaders(status, -1)
    }
}
