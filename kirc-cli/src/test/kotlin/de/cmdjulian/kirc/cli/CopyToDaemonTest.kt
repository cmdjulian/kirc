package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldContainExactly
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** `kirc copy SOURCE docker-daemon:NAME` loads the image under NAME, not under the source name (V23). */
class CopyToDaemonTest {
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

    private fun MiniRegistry.multiPlatform(repository: String, tag: String) {
        val amd64 = image(Platform("linux", "amd64"), repository)
        val arm64 = image(Platform("linux", "arm64"), repository)
        putManifest(repository, tag, MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode())
    }

    /** The tar of one `POST /images/load`. */
    private class LoadedTar(private val entries: Map<String, ByteArray>) {
        fun manifestEntries() = Json.parseToJsonElement(entries.getValue("manifest.json").decodeToString()).jsonArray

        fun repoTags(): List<String> = manifestEntries().flatMap { entry ->
            entry.jsonObject["RepoTags"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        }
    }

    /** A Docker Engine API stand-in that records the tar of every `POST /images/load`. */
    private class FakeDaemon : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val loaded = CopyOnWriteArrayList<LoadedTar>()

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    if (exchange.requestMethod == "POST" && exchange.requestURI.path.endsWith("/images/load")) {
                        loaded += LoadedTar(untar(exchange.requestBody.readAllBytes()))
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

        private fun untar(bytes: ByteArray): Map<String, ByteArray> = buildMap {
            TarArchiveInputStream(ByteArrayInputStream(bytes)).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    if (entry.isFile) put(entry.name, tar.readAllBytes())
                }
            }
        }

        override fun close() = server.stop(0)
    }
}
