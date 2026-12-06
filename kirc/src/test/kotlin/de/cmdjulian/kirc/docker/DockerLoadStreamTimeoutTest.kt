package de.cmdjulian.kirc.docker

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldNotBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

class DockerLoadStreamTimeoutTest {
    @Test
    fun `read timeout in caller-supplied load stream is not reported as InterruptedException`() {
        // the connection is accepted by the kernel backlog; the failure happens while writing the request body
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val stalledSource = object : InputStream() {
                override fun read(): Int = throw SocketTimeoutException("Read timed out")

                override fun read(b: ByteArray, off: Int, len: Int): Int = throw SocketTimeoutException("Read timed out")
            }

            val thrown = DockerDaemon.connect("tcp://127.0.0.1:${server.localPort}").use { daemon ->
                runCatching { daemon.load(stalledSource) }.exceptionOrNull()
            }

            // nobody interrupted this thread: a source read timeout must not surface as cancellation
            Thread.currentThread().isInterrupted.shouldBeFalse()
            thrown.shouldNotBeNull()
            thrown.shouldNotBeInstanceOf<InterruptedException>()
        }
    }
}
