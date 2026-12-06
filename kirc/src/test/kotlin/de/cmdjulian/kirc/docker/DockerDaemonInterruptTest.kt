package de.cmdjulian.kirc.docker

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F27: an interrupt that lands while [DockerDaemon.load] reads the daemon's answer (`res.body.readAllBytes()` on a
 * `SocketChannel` stream) surfaces as `ClosedByInterruptException` instead of `InterruptedException`, although
 * `KircException` promises that `InterruptedException` is never wrapped and [DockerEngineClient.request] maps it for
 * the request itself. In the coroutine facade this turns a cancellation/timeout into an IOException failure.
 */
@Timeout(30)
class DockerDaemonInterruptTest {
    @Test
    fun `an interrupt while reading the load response is an InterruptedException`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(UnixDomainSocketAddress.of(socketPath)) }
        val release = CountDownLatch(1)
        val daemonThread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader()
                    input.readLine()
                    var chunked = false
                    while (true) {
                        val header = input.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.equals("Transfer-Encoding: chunked", ignoreCase = true)) chunked = true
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
                    // The status and headers arrive, the body never completes until the test is done.
                    val out = Channels.newOutputStream(ch)
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n{\"stream\":".encodeToByteArray())
                    out.flush()
                    release.await()
                }
            } catch (_: Throwable) {
                // server closed
            }
        }

        val failure = AtomicReference<Throwable>()
        val finished = CountDownLatch(1)
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val caller = Thread.ofPlatform().start {
                    try {
                        daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)))
                    } catch (t: Throwable) {
                        failure.set(t)
                    } finally {
                        finished.countDown()
                    }
                }
                // Wait until the caller is reading the response body in DockerDaemon.load (past request()).
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (caller.stackTrace.none { it.methodName == "readAllBytes" } && System.nanoTime() < deadline) {
                    Thread.onSpinWait()
                }
                caller.interrupt()
                finished.await(20, TimeUnit.SECONDS)
            }
        } finally {
            release.countDown()
            server.close()
            daemonThread.interrupt()
        }

        failure.get().shouldNotBeNull().shouldBeInstanceOf<InterruptedException>()
    }
}
