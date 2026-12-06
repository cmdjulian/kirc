package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path

/**
 * S19: when the daemon rejects a streamed archive early, [DockerDaemon.load] (registry / [de.cmdjulian.kirc.image.ImageSource]
 * variant) must report the daemon's error, not the "Pipe closed" failure the exporter runs into only because the upload
 * was aborted.
 */
@Timeout(60)
class DockerDaemonStreamLoadEarlyErrorTest {
    @Test
    fun `streamLoad surfaces the daemon's early error instead of the aborted exporter's pipe error`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker-s19.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch)
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) {
                        val b = input.read()
                        if (b == -1) break
                        head.append(b.toChar())
                    }
                    input.readNBytes(512)
                    val body = "archive/tar: invalid tar header"
                    val response = "HTTP/1.1 500 Internal Server Error\r\nContent-Type: text/plain\r\n" +
                        "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    Channels.newOutputStream(ch).apply {
                        write(response.encodeToByteArray())
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        // a 4 MiB uncompressed layer: far more than the pipe and socket buffers can absorb, so the exporter is still
        // writing when the daemon answers
        val layer = ImageBuilder.layer(mapOf("big.bin" to "x".repeat(4 * 1024 * 1024)), MediaTypes.OCI_LAYER_TAR, Compression.NONE)
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer)).source()
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val e = shouldThrow<UnexpectedStatusException> { daemon.load(image, ImageReference.parse("alpine:3.21")) }
                e.message shouldContain "archive/tar: invalid tar header"
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }
}
