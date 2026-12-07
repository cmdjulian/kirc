package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.parse
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class MutateCommandTest {
    @Test
    fun `mutate of a multi-platform tag keeps the index and replaces only the mutated platform`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            val attestation = Descriptor(
                MediaTypes.OCI_MANIFEST,
                Digest.of("attestation".encodeToByteArray()),
                11,
                annotations = mapOf(
                    Annotations.DOCKER_REFERENCE_TYPE to Annotations.ATTESTATION_MANIFEST,
                    Annotations.DOCKER_REFERENCE_DIGEST to amd64.digest.toString(),
                ),
                platform = Platform("unknown", "unknown"),
            )
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64, attestation)).encode()
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, index)

            MutateCommand().parse(listOf("--platform", "linux/amd64", "-l", "org.example=1", "${registry.authority}/app:latest"))

            val (mediaType, bytes) = registry.manifest("app", "latest").shouldNotBeNull()
            mediaType shouldBe MediaTypes.OCI_INDEX
            val newIndex = Manifest.parse(bytes, mediaType).shouldBeInstanceOf<ImageIndex>()
            // the stale attestation of the old amd64 manifest is dropped, arm64 is untouched
            newIndex.manifests shouldHaveSize 2
            newIndex.manifests[1] shouldBe arm64
            val mutated = newIndex.manifests[0]
            mutated.platform shouldBe amd64.platform
            mutated.digest shouldNotBe amd64.digest
            val (mutatedType, mutatedBytes) = registry.manifest("app", mutated.digest.toString()).shouldNotBeNull()
            mutated.size shouldBe mutatedBytes.size.toLong()
            val manifest = Manifest.parse(mutatedBytes, mutatedType).shouldBeInstanceOf<ImageManifest>()
            val config = ImageConfig.parse(registry.blob("app", manifest.config.digest).shouldNotBeNull())
            config.config.shouldNotBeNull().labels shouldContain ("org.example" to "1")
        }
    }

    /** A tiny in-memory registry: manifests, blobs and chunked uploads, enough for `kirc mutate`. */
    private class MiniRegistry : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        private val manifests = ConcurrentHashMap<String, Pair<String, ByteArray>>()
        private val blobs = ConcurrentHashMap<String, ByteArray>()
        private val uploads = ConcurrentHashMap<String, ByteArrayOutputStream>()

        val authority: String get() = "127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange -> exchange.use { handle(it) } }
            server.start()
        }

        fun manifest(repository: String, reference: String): Pair<String, ByteArray>? = manifests["$repository/$reference"]

        fun blob(repository: String, digest: Digest): ByteArray? = blobs["$repository/$digest"]

        fun putManifest(repository: String, reference: String, mediaType: String, bytes: ByteArray) {
            manifests["$repository/${Digest.of(bytes)}"] = mediaType to bytes
            manifests["$repository/$reference"] = mediaType to bytes
        }

        /** Stores an image of [platform] in `app` and returns its index descriptor. */
        fun image(platform: Platform): Descriptor {
            val layer = "layer-${platform.architecture}".encodeToByteArray()
            blobs["app/${Digest.of(layer)}"] = layer
            val config = ImageConfig(architecture = platform.architecture, os = platform.os, config = ContainerConfig()).encode()
            blobs["app/${Digest.of(config)}"] = config
            val manifest = ImageManifest(
                MediaTypes.OCI_MANIFEST,
                Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
                listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(layer), layer.size.toLong())),
            ).encode()
            manifests["app/${Digest.of(manifest)}"] = MediaTypes.OCI_MANIFEST to manifest
            return Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifest), manifest.size.toLong(), platform = platform)
        }

        private fun handle(exchange: HttpExchange) {
            val path = exchange.requestURI.rawPath
            val method = exchange.requestMethod
            if (path == "/v2/" || path == "/v2") return exchange.send(200)
            val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }
                .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
            when {
                "/manifests/" in path -> {
                    val repository = path.substring(4, path.indexOf("/manifests/"))
                    val reference = path.substringAfter("/manifests/")
                    if (method == "PUT") {
                        val bytes = exchange.requestBody.readAllBytes()
                        putManifest(repository, reference, exchange.requestHeaders.getFirst("Content-Type"), bytes)
                        return exchange.send(201, headers = mapOf("Docker-Content-Digest" to Digest.of(bytes).toString()))
                    }
                    val (mediaType, bytes) = manifest(repository, reference) ?: return exchange.send(404)
                    val headers = mapOf("Content-Type" to mediaType, "Docker-Content-Digest" to Digest.of(bytes).toString())
                    exchange.send(200, bytes.takeIf { method != "HEAD" }, headers, bytes.size)
                }

                "/blobs/uploads" in path -> {
                    val repository = path.substring(4, path.indexOf("/blobs/uploads"))
                    val id = path.substringAfter("/blobs/uploads").removePrefix("/")
                    if (method == "POST") {
                        val session = UUID.randomUUID().toString()
                        uploads[session] = ByteArrayOutputStream()
                        return exchange.send(202, headers = mapOf("Location" to "/v2/$repository/blobs/uploads/$session", "Range" to "0-0"))
                    }
                    val content = uploads[id] ?: return exchange.send(404)
                    content.write(exchange.requestBody.readAllBytes())
                    if (method == "PATCH") {
                        return exchange.send(
                            202,
                            headers = mapOf("Location" to "/v2/$repository/blobs/uploads/$id", "Range" to "0-${content.size() - 1}"),
                        )
                    }
                    val digest = query.getValue("digest")
                    blobs["$repository/$digest"] = content.toByteArray()
                    exchange.send(201, headers = mapOf("Location" to "/v2/$repository/blobs/$digest", "Docker-Content-Digest" to digest))
                }

                "/blobs/" in path -> {
                    val repository = path.substring(4, path.indexOf("/blobs/"))
                    val bytes = blobs["$repository/${path.substringAfter("/blobs/")}"] ?: return exchange.send(404)
                    exchange.send(200, bytes.takeIf { method != "HEAD" }, mapOf("Content-Type" to "application/octet-stream"), bytes.size)
                }

                else -> exchange.send(404)
            }
        }

        private fun HttpExchange.send(status: Int, body: ByteArray? = null, headers: Map<String, String> = emptyMap(), length: Int = 0) {
            headers.forEach { (name, value) -> responseHeaders.add(name, value) }
            if (body != null) {
                sendResponseHeaders(status, body.size.toLong())
                responseBody.write(body)
            } else {
                if (length > 0) responseHeaders.add("Content-Length", length.toString())
                sendResponseHeaders(status, -1)
            }
        }

        override fun close() = server.stop(0)
    }

    @Test
    fun `prepareAppendedLayer gzips a plain tar and digests the uncompressed content`(@TempDir dir: Path) {
        val content = "plain layer content".repeat(1000).encodeToByteArray()
        val layer = Files.write(dir.resolve("layer.tar"), content)

        val prepared = prepareAppendedLayer(layer)
        try {
            prepared.diffId shouldBe Digest.of(content)
            prepared.temporary.shouldBeTrue()
            GZIPInputStream(Files.newInputStream(prepared.blob)).use { it.readAllBytes() } shouldBe content
        } finally {
            Files.deleteIfExists(prepared.blob)
        }
        Files.exists(layer).shouldBeTrue()
    }

    @Test
    fun `prepareAppendedLayer streams a gzip layer larger than 2 GiB uncompressed`(@TempDir dir: Path) {
        // 33 concatenated gzip members of 64 MiB zeros each: a few MiB on disk but 2.06 GiB uncompressed,
        // more than a single byte array can hold.
        val chunk = ByteArray(64 * 1024 * 1024)
        val members = 33
        val member = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(chunk) } }.toByteArray()
        val layer = dir.resolve("big.tar.gz")
        Files.newOutputStream(layer).use { out -> repeat(members) { out.write(member) } }
        val sha = MessageDigest.getInstance("SHA-256")
        repeat(members) { sha.update(chunk) }
        val expected = Digest.parse("sha256:" + sha.digest().toHexString())

        val prepared = prepareAppendedLayer(layer)

        prepared.diffId shouldBe expected
        prepared.blob shouldBe layer
        prepared.temporary.shouldBeFalse()
    }
}
