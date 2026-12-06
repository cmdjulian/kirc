package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * F19: when the export feeding [DockerDaemon.load] fails, the upload to the daemon must be aborted (no terminating
 * `0\r\n\r\n` chunk) and the export error must reach the caller as the primary exception, not as a suppressed one.
 */
class DockerDaemonStreamLoadTest {
    @Test
    fun `failed export aborts the upload and surfaces the export error`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker-f19.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val sawTerminatingChunk = AtomicBoolean(false)
        val served = CountDownLatch(1)
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    while (true) {
                        val sizeLine = input.readLine() ?: break
                        val size = sizeLine.trim().toInt(16)
                        if (size == 0) {
                            sawTerminatingChunk.set(true)
                            break
                        }
                        repeat(size) { input.read() }
                        input.readLine()
                    }
                    if (sawTerminatingChunk.get()) {
                        // what a real daemon answers for a cleanly terminated but truncated tar
                        val body = "{\"errorDetail\":{\"message\":\"unexpected EOF\"},\"error\":\"unexpected EOF\"}\n"
                        val out = Channels.newOutputStream(ch)
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".encodeToByteArray())
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            } finally {
                served.countDown()
            }
        }
        val image = ImageBuilder.image(Platform("linux", "amd64")).source()
        val failing = object : ImageSource {
            override fun root(): Descriptor = image.root()

            override fun manifest(descriptor: Descriptor): ByteArray = image.manifest(descriptor)

            override fun blob(descriptor: Descriptor): BlobSource = throw NotFoundException("blob ${descriptor.digest} unknown")
        }
        try {
            val thrown = DockerDaemon.connect(socketPath).use { daemon ->
                runCatching { daemon.load(failing, ImageReference.parse("alpine:3.21")) }.exceptionOrNull()
            }
            served.await(10, TimeUnit.SECONDS)
            // the daemon must not receive a properly terminated (truncated) tar upload
            sawTerminatingChunk.get().shouldBeFalse()
            // and the caller must see the real export error, not the daemon's complaint about the truncated stream
            shouldThrow<NotFoundException> { throw thrown ?: AssertionError("load unexpectedly succeeded") }
        } finally {
            server.close()
            thread.interrupt()
        }
    }
}
