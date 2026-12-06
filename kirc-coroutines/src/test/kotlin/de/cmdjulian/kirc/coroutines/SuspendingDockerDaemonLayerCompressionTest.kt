package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * F52: `load` sends a plain tar stream by default and compresses the whole tar stream sent to the daemon only when
 * `compression` is requested, matching `export` (the parameter used to be called `layerCompression`, which it never was).
 */
@Timeout(60)
class SuspendingDockerDaemonLayerCompressionTest {
    private val amd64 = Platform("linux", "amd64")

    @Test
    suspend fun `load without compression sends a plain tar stream to the daemon`() {
        val bytes = loadBody { daemon, image -> daemon.load(image, ImageReference.parse("app:v1")) }
        withClue("the docker load body is a plain tar, not a gzip-compressed archive") { bytes.isGzip() shouldBe false }
    }

    @Test
    suspend fun `load with gzip compression sends a gzip-compressed tar stream to the daemon`() {
        val bytes = loadBody { daemon, image -> daemon.load(image, ImageReference.parse("app:v1"), compression = Compression.GZIP) }
        withClue("the docker load body is the gzip-compressed tar") { bytes.isGzip() shouldBe true }
        val tar = GZIPInputStream(ByteArrayInputStream(bytes)).readAllBytes()
        withClue("the decompressed body is a tar archive (ustar magic at offset 257)") {
            String(tar, 257, 5, Charsets.US_ASCII) shouldBe "ustar"
        }
    }

    private suspend fun loadBody(load: suspend (SuspendingDockerDaemon, ImageSource) -> Unit): ByteArray {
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
            SuspendingDockerDaemon.connect("tcp://127.0.0.1:${server.localPort}").use { daemon -> load(daemon, image.source()) }
            thread.join(10_000)
            return body.get()!!
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    private fun ByteArray.isGzip(): Boolean = size >= 2 && this[0] == 0x1f.toByte() && this[1] == 0x8b.toByte()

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
