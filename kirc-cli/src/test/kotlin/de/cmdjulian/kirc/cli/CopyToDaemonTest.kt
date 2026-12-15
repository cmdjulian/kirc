package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** `kirc copy SOURCE docker-daemon:NAME` loads the image under NAME, with the platform filter and image selector (V23, V76). */
class CopyToDaemonTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `registry to daemon loads the image under the destination name`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            FakeDaemon().use { daemon ->
                registry.multiPlatform("app", "latest")

                daemon.command().parse(
                    listOf("-q", "--platform", "linux/amd64", "${registry.authority}/app:latest", "docker-daemon:myapp:dev"),
                )

                val loaded = daemon.loaded.single()
                loaded.repoTags() shouldContainExactly listOf("myapp:dev")
            }
        }
    }

    @Test
    fun `archive to daemon loads only the selected platform under the destination name`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            FakeDaemon().use { daemon ->
                registry.multiPlatform("app", "latest")
                val archive = dir.resolve("multi.tar")
                export(registry, archive, "app:latest")

                daemon.command().parse(listOf("-q", "--platform", "linux/arm64", archive.toString(), "docker-daemon:app:arm"))

                val loaded = daemon.loaded.single()
                loaded.repoTags() shouldContainExactly listOf("app:arm")
                loaded.blobs() shouldContain layerDigest(Platform("linux", "arm64"))
                loaded.blobs() shouldNotContain layerDigest(Platform("linux", "amd64"))
            }
        }
    }

    @Test
    fun `archive to daemon loads only the image chosen with the archive selector`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            FakeDaemon().use { daemon ->
                registry.multiPlatform("web", "1")
                val db = registry.image(Platform("linux", "s390x"), "db")
                registry.putManifest("db", "1", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(db)).encode())
                val archive = dir.resolve("bundle.tar")
                export(registry, archive, "web:1", "db:1")

                daemon.command().parse(listOf("-q", "--all", "archive:$archive:${registry.authority}/web:1", "docker-daemon:web:1"))

                val loaded = daemon.loaded.single()
                loaded.repoTags() shouldContainExactly listOf("web:1")
                loaded.blobs() shouldContain layerDigest(Platform("linux", "arm64"))
                loaded.blobs() shouldNotContain layerDigest(Platform("linux", "s390x"))
            }
        }
    }

    @Test
    fun `archive to daemon sends the archive unchanged when its only image already has the destination name`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            FakeDaemon().use { daemon ->
                registry.multiPlatform("app", "latest")
                val archive = dir.resolve("same.tar")
                export(registry, archive, "app:latest")

                daemon.command().parse(listOf("-q", archive.toString(), "docker-daemon:${registry.authority}/app:latest"))

                daemon.loaded.single().bytes shouldBe Files.readAllBytes(archive)
            }
        }
    }

    // W66: a digest in the daemon name was accepted, but the archive carries only tags, so the image loaded untagged.
    @Test
    fun `a digest in the daemon destination is rejected before anything is loaded`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            FakeDaemon().use { daemon ->
                registry.multiPlatform("app", "latest")
                val digest = "sha256:" + "a".repeat(64)

                for (destination in listOf("docker-daemon:myapp@$digest", "docker-daemon:myapp:dev@$digest")) {
                    val error = shouldThrow<UsageError> {
                        daemon.command().parse(listOf("-q", "${registry.authority}/app:latest", destination))
                    }
                    error.message shouldBe "a docker-daemon: destination must be name[:tag], not a digest: $destination"
                }

                daemon.loaded.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `archive loaded unchanged reports the same counts as a renaming load`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            FakeDaemon().use { daemon ->
                registry.multiPlatform("app", "latest")
                val archive = dir.resolve("same.tar")
                export(registry, archive, "app:latest")

                val unchanged = copyJson(daemon, archive.toString(), "docker-daemon:${registry.authority}/app:latest")
                val renamed = copyJson(daemon, archive.toString(), "docker-daemon:app:renamed")

                daemon.loaded.first().bytes shouldBe Files.readAllBytes(archive)
                unchanged.action shouldBe "loaded"
                (unchanged.manifests to unchanged.blobs) shouldBe (renamed.manifests to renamed.blobs)
                unchanged.transferredBytes shouldBe Files.size(archive)
                unchanged.blobs shouldBe 2
            }
        }
    }

    @Test
    fun `archive without an image for this machine still loads unchanged under its own name`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            FakeDaemon().use { daemon ->
                val db = registry.image(Platform("linux", "s390x"), "db")
                registry.putManifest("db", "1", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(db)).encode())
                val archive = dir.resolve("db.tar")
                export(registry, archive, "db:1")

                val receipt = copyJson(daemon, archive.toString(), "docker-daemon:${registry.authority}/db:1")

                daemon.loaded.single().bytes shouldBe Files.readAllBytes(archive)
                receipt.action shouldBe "loaded"
                receipt.transferredBytes shouldBe Files.size(archive)
            }
        }
    }

    private suspend fun copyJson(daemon: FakeDaemon, vararg args: String): CopyOutput {
        val buffer = ByteArrayOutputStream()
        val previous = System.out
        try {
            System.setOut(PrintStream(buffer, true, StandardCharsets.UTF_8))
            daemon.command().parse(listOf("--json", *args))
        } finally {
            System.setOut(previous)
        }
        return CliJson.decodeFromString(CopyOutput.serializer(), buffer.toString(StandardCharsets.UTF_8).trim())
    }

    private fun MiniRegistry.multiPlatform(repository: String, tag: String) {
        val amd64 = image(Platform("linux", "amd64"), repository)
        val arm64 = image(Platform("linux", "arm64"), repository)
        putManifest(repository, tag, MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode())
    }

    private fun export(registry: MiniRegistry, target: Path, vararg names: String) {
        RegistryClient.create().use { client ->
            val references = names.map { ImageReference.parse("${registry.authority}/$it") }
            client.images().export(references, target, PlatformFilter.all())
        }
    }

    private fun layerDigest(platform: Platform): String = Digest.of("layer-${platform.architecture}".encodeToByteArray()).hex

    /** The tar of one `POST /images/load`. */
    private class LoadedTar(val bytes: ByteArray) {
        private val entries: Map<String, ByteArray> = buildMap {
            TarArchiveInputStream(ByteArrayInputStream(bytes)).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    if (entry.isFile) put(entry.name, tar.readAllBytes())
                }
            }
        }

        fun manifestEntries() = Json.parseToJsonElement(entries.getValue("manifest.json").decodeToString()).jsonArray

        fun repoTags(): List<String> = manifestEntries().flatMap { entry ->
            entry.jsonObject["RepoTags"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        }

        fun blobs(): List<String> = entries.keys.filter { it.startsWith("blobs/sha256/") }.map { it.removePrefix("blobs/sha256/") }
    }

    /** A Docker Engine API stand-in that records the tar of every `POST /images/load`. */
    private class FakeDaemon : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val loaded = CopyOnWriteArrayList<LoadedTar>()

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    if (exchange.requestMethod == "POST" && exchange.requestURI.path.endsWith("/images/load")) {
                        loaded += LoadedTar(exchange.requestBody.readAllBytes())
                        val body = "{\"stream\":\"Loaded image\\n\"}\n".encodeToByteArray()
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.write(body)
                    } else {
                        exchange.sendResponseHeaders(404, -1)
                    }
                }
            }
            server.start()
        }

        fun command() = CopyCommand { SuspendingDockerDaemon.connect("http://127.0.0.1:${server.address.port}") }

        override fun close() = server.stop(0)
    }
}
