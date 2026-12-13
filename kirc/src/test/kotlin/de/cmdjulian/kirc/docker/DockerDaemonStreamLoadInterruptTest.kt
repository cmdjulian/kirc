package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import io.kotest.matchers.longs.shouldBeZero
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DockerDaemonStreamLoadInterruptTest {
    @Test
    fun `interrupting the caller while it waits for export data throws InterruptedException and joins the exporter`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val headersReceived = CountDownLatch(1)
        val serverThread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    headersReceived.countDown()
                    // Drain whatever arrives and never answer.
                    while (input.read() >= 0) {
                        // discard
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }

        val exporterStalled = CountDownLatch(1)
        val exporterExited = CountDownLatch(1)
        val neverReleased = CountDownLatch(1)
        val stalledSource = object : ImageSource {
            override fun root(): Descriptor {
                try {
                    exporterStalled.countDown()
                    neverReleased.await()
                    error("unreachable")
                } catch (e: InterruptedException) {
                    // Like a real transfer, the exporter reports its own cancellation as an I/O failure.
                    throw IOException("exporter aborted", e)
                } finally {
                    exporterExited.countDown()
                }
            }

            override fun manifest(descriptor: Descriptor): ByteArray = error("unused")

            override fun blob(descriptor: Descriptor): BlobSource = error("unused")
        }

        val thrown = AtomicReference<Throwable>()
        val exporterLeftAtReturn = AtomicReference<Long>()
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                val caller = Thread.ofPlatform().start {
                    try {
                        daemon.load(stalledSource, ImageReference.parse("alpine:3.21"))
                    } catch (t: Throwable) {
                        thrown.set(t)
                    } finally {
                        exporterLeftAtReturn.set(exporterExited.count)
                    }
                }
                exporterStalled.await(10, TimeUnit.SECONDS)
                headersReceived.await(10, TimeUnit.SECONDS)
                // Wait until the caller is parked inside PipedInputStream.read (wait(1000)).
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (caller.state != Thread.State.TIMED_WAITING &&
                    caller.state != Thread.State.WAITING &&
                    System.nanoTime() < deadline
                ) {
                    Thread.onSpinWait()
                }
                caller.interrupt()
                caller.join(TimeUnit.SECONDS.toMillis(10))
            }
        } finally {
            server.close()
            serverThread.interrupt()
        }

        thrown.get().shouldNotBeNull().shouldBeInstanceOf<InterruptedException>()
        exporterLeftAtReturn.get().shouldNotBeNull().shouldBeZero()
    }
}
