package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.model.ImageReference
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket

class DockerEngineMalformedResponseTest {
    @Test
    fun `non-HTTP status line from daemon surfaces as NetworkException`() {
        withRawServer("SSH-2.0-OpenSSH_9.6\r\n") { port ->
            DockerDaemon.connect("tcp://127.0.0.1:$port").use { daemon ->
                shouldThrow<NetworkException> { daemon.exists(ImageReference.parse("alpine:3.21")) }
            }
        }
    }

    @Test
    fun `corrupted chunk header in daemon response surfaces as KircException`() {
        withRawServer("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n") { port ->
            DockerDaemon.connect("tcp://127.0.0.1:$port").use { daemon ->
                shouldThrow<KircException> { daemon.load(ByteArrayInputStream(byteArrayOf(1))) }
            }
        }
    }

    @Test
    fun `negative chunk size in daemon response surfaces as KircException`() {
        withRawServer("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-5\r\nabcde\r\n0\r\n\r\n") { port ->
            DockerDaemon.connect("tcp://127.0.0.1:$port").use { daemon ->
                shouldThrow<KircException> { daemon.load(ByteArrayInputStream(byteArrayOf(1))) }
            }
        }
    }

    private fun withRawServer(raw: String, block: (Int) -> Unit) {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    drainHttpRequest(sock.inputStream)
                    sock.outputStream.apply {
                        write(raw.encodeToByteArray())
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            block(server.localPort)
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    private fun drainHttpRequest(input: InputStream) {
        val headerBuf = ByteArrayOutputStream()
        while (!headerBuf.toString().endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b == -1) return
            headerBuf.write(b)
        }
        if (headerBuf.toString().contains("Transfer-Encoding: chunked", ignoreCase = true)) {
            val bodyBuf = ByteArrayOutputStream()
            while (!bodyBuf.toString().endsWith("0\r\n\r\n")) {
                val b = input.read()
                if (b == -1) return
                bodyBuf.write(b)
            }
        }
    }
}
