package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.UnexpectedStatusException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path

class DockerDaemonEarlyErrorTest {
    @Test
    fun `load surfaces the daemon's early error response instead of a broken pipe`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        // like Go net/http: reject the archive after the first tar header, answer, and close without draining the body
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
        // 20 MiB of non-tar data, far more than the socket buffers can absorb
        val notAnImage = object : InputStream() {
            var remaining = 20L * 1024 * 1024

            override fun read(): Int = if (remaining-- > 0) 'x'.code else -1

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val n = minOf(len.toLong(), remaining).toInt()
                b.fill('x'.code.toByte(), off, off + n)
                remaining -= n
                return n
            }
        }
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val e = shouldThrow<UnexpectedStatusException> { daemon.load(notAnImage) }
                e.message shouldContain "HTTP 500: archive/tar: invalid tar header"
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }
}
