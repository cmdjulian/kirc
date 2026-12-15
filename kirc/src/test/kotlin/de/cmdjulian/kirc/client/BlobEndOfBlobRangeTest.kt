package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * W69: a range starting at the end of the blob (a resume after every byte arrived, or `blobRange` at the size of the
 * blob) is answered by registry:2 and S3 with a 416 whose `Content-Range` gives that size: that is the end of the
 * blob, not an error.
 */
@Timeout(60)
class BlobEndOfBlobRangeTest {
    private val content = Random.nextBytes(50_000)
    private val digest = Digest.of(content)
    private val toClose = CopyOnWriteArrayList<AutoCloseable>()

    @AfterEach
    fun close() {
        toClose.reversed().forEach { it.close() }
    }

    private fun client(endpoint: URI, registry: Registry, maxAttempts: Int) = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, endpoint).build())
        .maxAttempts(maxAttempts)
        .build()
        .also { toClose += it }

    /** Like registry:2 / S3 storage: a range starting at or beyond the size of the blob is answered with 416. */
    private fun rangeAnswer(range: String?): Triple<Int, String, ByteArray> {
        val start = range!!.removePrefix("bytes=").substringBefore('-').toInt()
        return if (start >= content.size) {
            Triple(416, "Content-Range: bytes */${content.size}\r\n", ByteArray(0))
        } else {
            Triple(206, "Content-Range: bytes $start-${content.size - 1}/${content.size}\r\n", content.copyOfRange(start, content.size))
        }
    }

    @Test
    fun `a blob range at the size of the blob is empty`() {
        val server = TestServer.http().also { toClose += it }
        server.handler = { exchange ->
            if (exchange.requestURI.rawPath == "/v2/foo/bar/blobs/$digest") {
                val [status, header, body] = rangeAnswer(exchange.requestHeaders.getFirst("Range"))
                exchange.respond(status, body, "Content-Range" to header.substringAfter(": ").trim())
            } else {
                exchange.respond(200)
            }
        }
        val registry = Registry(server.authority)
        val repository = RepositoryRef(registry, Repository("foo/bar"))
        val client = client(server.base, registry, maxAttempts = 1)

        client.blobRange(repository, digest, content.size.toLong()).use { it.readAllBytes() } shouldBe ByteArray(0)
        client.blobRange(repository, digest, content.size.toLong(), 10).use { it.readAllBytes() } shouldBe ByteArray(0)
        // beyond the size it still is an error
        shouldThrow<UnexpectedStatusException> { client.blobRange(repository, digest, content.size + 1L) }.statusCode shouldBe 416
    }

    @Test
    fun `a chunked download broken after its last byte is resumed at the end of the blob and completes`() {
        val ranges = CopyOnWriteArrayList<String?>()
        val server = RawServer { path, range, out ->
            when {
                path == "/v2/" -> out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())

                range == null -> {
                    ranges += null
                    // every byte in one chunk, then the connection breaks before the terminating chunk
                    out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".encodeToByteArray())
                    out.write("${content.size.toString(16)}\r\n".encodeToByteArray())
                    out.write(content)
                    out.write("\r\n".encodeToByteArray())
                }

                else -> {
                    ranges += range
                    val [status, header, body] = rangeAnswer(range)
                    val reason = if (status == 416) "Range Not Satisfiable" else "Partial Content"
                    val head = "HTTP/1.1 $status $reason\r\n${header}Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    out.write(head.encodeToByteArray())
                    out.write(body)
                }
            }
        }.also { toClose += it }
        val registry = Registry("127.0.0.1:${server.port}")
        val repository = RepositoryRef(registry, Repository("foo/bar"))

        client(URI("http://127.0.0.1:${server.port}"), registry, maxAttempts = 2).blob(repository, digest).use {
            it.readAllBytes()
        } shouldBe content

        ranges.shouldContainExactly(null, "bytes=${content.size}-")
    }

    /** A minimal HTTP/1.1 server answering one request per connection with [respond](path, Range header, output). */
    private class RawServer(private val respond: (String, String?, OutputStream) -> Unit) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int get() = socket.localPort

        init {
            Thread {
                while (!socket.isClosed) {
                    val connection = try {
                        socket.accept()
                    } catch (_: IOException) {
                        break
                    }
                    Thread { serve(connection) }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

        private fun serve(connection: Socket) {
            connection.use {
                try {
                    val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val path = reader.readLine().split(' ')[1]
                    var range: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
                    }
                    val out = it.getOutputStream()
                    respond(path, range, out)
                    out.flush()
                } catch (_: IOException) {
                    // client went away
                }
            }
        }

        override fun close() {
            socket.close()
        }
    }
}
