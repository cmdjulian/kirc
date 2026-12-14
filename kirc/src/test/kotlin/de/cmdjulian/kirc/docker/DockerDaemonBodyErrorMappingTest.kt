package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Response bodies read by [DockerDaemon] after [DockerEngineClient.request] returned bypass the IOException mapping:
 * an interrupt during the body read surfaces as a raw IOException (ClosedByInterruptException) instead of
 * InterruptedException, and a daemon that drops mid-stream surfaces as a raw EOFException / CorruptArchiveException
 * instead of NetworkException.
 */
class DockerDaemonBodyErrorMappingTest {
    /** Serves exactly one connection: drains the request, lets [respond] write the response, then closes. */
    private fun serveOnce(socketPath: Path, respond: (OutputStream) -> Unit): Pair<ServerSocketChannel, Thread> {
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader(Charsets.ISO_8859_1)
                    var chunked = false
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.equals("Transfer-Encoding: chunked", ignoreCase = true)) chunked = true
                    }
                    if (chunked) {
                        while (true) {
                            val size = (input.readLine() ?: break).trim().toInt(16)
                            if (size == 0) {
                                input.readLine()
                                break
                            }
                            repeat(size) { input.read() }
                            input.readLine()
                        }
                    }
                    val out = Channels.newOutputStream(ch)
                    respond(out)
                    out.flush()
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        return server to thread
    }

    @Test
    fun `interrupt while load reads the progress stream surfaces as InterruptedException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val release = CountDownLatch(1)
        val (server, serverThread) = serveOnce(socketPath) { out ->
            // headers + one progress chunk, then hold the stream open like a daemon still importing
            val progress = "{\"stream\":\"Loading layer\"}\n"
            out.write(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${progress.length.toString(16)}\r\n$progress\r\n"
                    .encodeToByteArray(),
            )
            out.flush()
            release.await(30, TimeUnit.SECONDS)
        }
        val failure = AtomicReference<Throwable>()
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val caller = Thread.ofVirtual().start {
                    try {
                        daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                    } catch (t: Throwable) {
                        failure.set(t)
                    }
                }
                // wait until the caller is blocked inside the body read (past DockerEngineClient.request)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (caller.stackTrace.none { it.methodName == "readAllBytes" }) {
                    check(System.nanoTime() < deadline) { "caller never reached readAllBytes" }
                    Thread.onSpinWait()
                }
                caller.interrupt()
                caller.join(10_000)
            }
        } finally {
            release.countDown()
            server.close()
            serverThread.interrupt()
        }
        failure.get().shouldNotBeNull().shouldBeInstanceOf<InterruptedException>()
    }

    @Test
    fun `daemon dropping the connection mid load stream surfaces as NetworkException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val (server, serverThread) = serveOnce(socketPath) { out ->
            // announces a 0x100-byte chunk but only sends a few bytes, then closes
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n100\r\n{\"stream\":".encodeToByteArray())
        }
        var failure: Throwable? = null
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                try {
                    daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                } catch (t: Throwable) {
                    failure = t
                }
            }
        } finally {
            server.close()
            serverThread.interrupt()
        }
        failure.shouldNotBeNull().shouldBeInstanceOf<NetworkException>()
    }

    @Test
    fun `daemon dropping the connection mid save surfaces as NetworkException, not CorruptArchiveException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val tarBytes = ByteArrayOutputStream().also { out ->
            ImageOperations.export(
                ImageBuilder.image(Platform("linux", "amd64")).source(),
                ImageReference.parse("alpine:3.21"),
                out,
                ArchiveFormat.DOCKER_25,
            )
        }.toByteArray()
        val (server, serverThread) = serveOnce(socketPath) { out ->
            // announce the full archive as one chunk, send only half of it, then drop the connection
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${tarBytes.size.toString(16)}\r\n".encodeToByteArray())
            out.write(tarBytes, 0, tarBytes.size / 2)
        }
        var failure: Throwable? = null
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                try {
                    daemon.source(ImageReference.parse("alpine:3.21")).close()
                } catch (t: Throwable) {
                    failure = t
                }
            }
        } finally {
            server.close()
            serverThread.interrupt()
        }
        failure.shouldNotBeNull().shouldBeInstanceOf<NetworkException>()
    }

    @Test
    fun `a Content-Length load answer cut off before its end surfaces as NetworkException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val error = "{\"errorDetail\":{\"message\":\"archive/tar: invalid tar header\"},\"error\":\"archive/tar: invalid tar header\"}\n"
        val (server, serverThread) = serveOnce(socketPath) { out ->
            // announces the whole error line, sends only its first 40 bytes, then closes
            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${error.length}\r\n\r\n${error.take(40)}".encodeToByteArray())
        }
        var failure: Throwable? = null
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                try {
                    daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3)))
                } catch (t: Throwable) {
                    failure = t
                }
            }
        } finally {
            server.close()
            serverThread.interrupt()
        }
        failure.shouldNotBeNull().shouldBeInstanceOf<NetworkException>()
    }

    @Test
    fun `a save error the daemon writes into the 200 stream surfaces as the daemon's error`(@TempDir dir: Path) {
        val socketPath = dir.resolve("d.sock")
        val tarBytes = ByteArrayOutputStream().also { out ->
            ImageOperations.export(
                ImageBuilder.image(Platform("linux", "amd64")).source(),
                ImageReference.parse("alpine:3.21"),
                out,
                ArchiveFormat.DOCKER_25,
            )
        }.toByteArray()
        val message = "content digest sha256:0123 not found"
        // like moby's getImagesGet: part of the tar, then streamformatter.FormatError, then a clean end of the response
        val error = "{\"errorDetail\":{\"message\":\"$message\"},\"error\":\"$message\"}\r\n".encodeToByteArray()
        val body = tarBytes.copyOfRange(0, tarBytes.size / 2) + error
        val (server, serverThread) = serveOnce(socketPath) { out ->
            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${body.size.toString(16)}\r\n".encodeToByteArray())
            out.write(body)
            out.write("\r\n0\r\n\r\n".encodeToByteArray())
        }
        var failure: Throwable? = null
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                try {
                    daemon.source(ImageReference.parse("alpine:3.21")).close()
                } catch (t: Throwable) {
                    failure = t
                }
            }
        } finally {
            server.close()
            serverThread.interrupt()
        }
        val exception = failure.shouldNotBeNull().shouldBeInstanceOf<UnexpectedStatusException>()
        exception.message shouldContain message
        exception.cause.shouldBeInstanceOf<CorruptArchiveException>()
    }
}
