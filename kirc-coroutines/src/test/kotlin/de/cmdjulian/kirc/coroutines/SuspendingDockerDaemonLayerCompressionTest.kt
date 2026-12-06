package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

/**
 * F52: `load(layerCompression = ...)` must compress the layers, not the whole `docker load` tar stream. A gzip
 * compressed load body means the whole archive was compressed (the archive-wide `compression` export option).
 */
@Timeout(60)
class SuspendingDockerDaemonLayerCompressionTest {
    private val amd64 = Platform("linux", "amd64")

    @Test
    suspend fun `load with layerCompression sends an uncompressed tar stream to the daemon`() {
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val body = AtomicReference<ByteArray>()
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    val input = sock.inputStream.buffered()
                    val headers = generateSequence { readLine(input)?.takeIf { it.isNotEmpty() } }.toList()
                    if (headers.any { it.equals("Transfer-Encoding: chunked", ignoreCase = true) }) {
                        body.set(dechunk(input))
                    }
                    sock.outputStream.apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".encodeToByteArray())
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("l1", Compression.NONE)))
            SuspendingDockerDaemon.connect("tcp://127.0.0.1:${server.localPort}").use { daemon ->
                daemon.load(image.source(), ImageReference.parse("app:v1"), layerCompression = Compression.GZIP)
            }
            thread.join(10_000)
            val bytes = body.get()!!
            val gzipped = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
            withClue("the docker load body is a plain tar, not a gzip-compressed archive") { gzipped shouldBe false }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            sb.append(c.toChar())
        }
    }

    private fun dechunk(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = readLine(input)!!.substringBefore(';').trim().toInt(16)
            if (size == 0) {
                readLine(input)
                return out.toByteArray()
            }
            out.write(input.readNBytes(size))
            readLine(input)
        }
    }
}
