package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.model.ImageReference
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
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

                            requestLine.startsWith("POST /images/load") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 32\r\n\r\n{\"stream\":\"Loaded image: a:1\"}\n"

                            requestLine.startsWith("DELETE /images/alpine%3A3.21") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n[]"

                            else ->
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                        }
                        val out = Channels.newOutputStream(ch)
                        out.write(response.encodeToByteArray())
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
}
