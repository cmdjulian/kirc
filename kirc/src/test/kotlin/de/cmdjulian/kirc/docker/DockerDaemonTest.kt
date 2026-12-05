package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

class DockerDaemonTest {
    @Test
    fun `exists, load, and remove work over a Unix domain socket`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker.sock")
        val lastRequest = AtomicReference<String>()
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val tarBytes = ByteArrayOutputStream().also { out ->
            val ref = ImageReference.parse("alpine:3.21")
            ImageOperations.export(ImageBuilder.image(Platform("linux", "amd64")).source(), ref, out, ArchiveFormat.DOCKER_25)
        }.toByteArray()
        val thread = Thread.startVirtualThread {
            try {
                while (true) {
                    val client = server.accept()
                    client.use { ch ->
                        val input = Channels.newInputStream(ch).bufferedReader()
                        val requestLine = input.readLine() ?: return@use
                        lastRequest.set(requestLine)
                        var isChunked = false
                        while (true) {
                            val h = input.readLine() ?: break
                            if (h.isEmpty()) break
                            if (h.equals("Transfer-Encoding: chunked", ignoreCase = true)) isChunked = true
                        }
                        if (isChunked) {
                            while (true) {
                                val sizeLine = input.readLine() ?: break
                                val size = sizeLine.trim().toInt(16)
                                if (size == 0) {
                                    input.readLine()
                                    break
                                }
                                repeat(size) { input.read() }
                                input.readLine()
                            }
                        }
                        val response = when {
                            requestLine.startsWith("GET /images/alpine%3A3.21/json") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}"

                            requestLine.startsWith("GET /images/missing%3Alatest/json") ->
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"

                            requestLine.startsWith("GET /images/alpine%3A3.21/get") -> null

                            requestLine.startsWith("GET /images/error%3Alatest/json") ->
                                "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 4\r\n\r\nfail"

                            requestLine.startsWith("POST /images/load") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 32\r\n\r\n{\"stream\":\"Loaded image: a:1\"}\n"

                            requestLine.startsWith("DELETE /images/alpine%3A3.21") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n[]"

                            else ->
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                        }
                        val out = Channels.newOutputStream(ch)
                        if (response == null) {
                            val hex = tarBytes.size.toString(16)
                            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n$hex\r\n".encodeToByteArray())
                            out.write(tarBytes)
                            out.write("\r\n0\r\n\r\n".encodeToByteArray())
                        } else {
                            out.write(response.encodeToByteArray())
                        }
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                daemon.exists(ImageReference.parse("alpine:3.21")).shouldBeTrue()
                daemon.exists(ImageReference.parse("missing:latest")).shouldBeFalse()
                shouldThrow<UnexpectedStatusException> {
                    daemon.exists(ImageReference.parse("error:latest"))
                }.statusCode shouldBe 500
                daemon.source(ImageReference.parse("alpine:3.21")).use { src ->
                    src.root().size shouldBe src.manifest(src.root()).size.toLong()
                }
                daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)))
                lastRequest.get() shouldBe "POST /images/load HTTP/1.1"
                daemon.remove(ImageReference.parse("alpine:3.21"))
                shouldThrow<NotFoundException> { daemon.remove(ImageReference.parse("missing:latest")) }
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    @Test
    fun `load surfaces errorDetail from daemon stream`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker-err.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val tarBytes = ByteArrayOutputStream().also { out ->
            val ref = ImageReference.parse("alpine:3.21")
            ImageOperations.export(ImageBuilder.image(Platform("linux", "amd64")).source(), ref, out, ArchiveFormat.DOCKER_25)
        }.toByteArray()
        val thread = Thread.startVirtualThread {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    while (true) {
                        val sizeLine = input.readLine() ?: break
                        val size = sizeLine.trim().toInt(16)
                        if (size == 0) break
                        repeat(size) { input.read() }
                        input.readLine()
                    }
                    val body = "{\"errorDetail\":{\"message\":\"invalid tar\"},\"error\":\"invalid tar\"}\n"
                    val out = Channels.newOutputStream(ch)
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body").encodeToByteArray())
                    out.flush()
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                shouldThrow<KircException> {
                    daemon.load(ByteArrayInputStream(byteArrayOf(1, 2)))
                }
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }
}
