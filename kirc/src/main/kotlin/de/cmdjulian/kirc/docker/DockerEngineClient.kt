package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnexpectedStatusException
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Path

/**
 * Minimal streaming HTTP/1.1 client over a Docker Engine socket (`unix://` via [UnixDomainSocketAddress] or `tcp://` /
 * `http://` via [InetSocketAddress]). Pure JDK 21 NIO, native-image safe.
 */
internal class DockerEngineClient private constructor(private val address: SocketAddress, private val display: String) {
    class Response(val status: Int, val headers: Map<String, String>, val body: InputStream, private val channel: SocketChannel) :
        AutoCloseable {
        override fun close() {
            try {
                body.close()
            } finally {
                channel.close()
            }
        }
    }

    @Throws(InterruptedException::class)
    fun request(method: String, path: String, contentType: String? = null, body: ((OutputStream) -> Unit)? = null): Response {
        if (Thread.interrupted()) throw InterruptedException()
        val channel = openChannel()
        try {
            val out = Channels.newOutputStream(channel)
            val header = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: localhost\r\n")
                append("Connection: close\r\n")
                if (contentType != null) append("Content-Type: ").append(contentType).append("\r\n")
                if (body != null) append("Transfer-Encoding: chunked\r\n")
                append("\r\n")
            }
            out.write(header.encodeToByteArray())
            if (body != null) {
                val chunked = ChunkedOutputStream(out)
                body(chunked)
                chunked.finish()
            }
            out.flush()

            val input = BufferedInputStream(Channels.newInputStream(channel), BUFFER_SIZE)
            val statusLine = readLine(input) ?: throw EOFException("unexpected EOF reading status line from $display")
            val status = parseStatus(statusLine)
            val headers = readHeaders(input)
            val contentLength = headers["content-length"]?.toLongOrNull()
            val responseStream = when {
                headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> ChunkedInputStream(input)
                contentLength != null -> BoundedInputStream(input, contentLength)
                else -> input
            }
            return Response(status, headers, responseStream, channel)
        } catch (e: InterruptedIOException) {
            closeQuietly(channel)
            throw InterruptedException(e.message)
        } catch (e: IOException) {
            closeQuietly(channel)
            if (Thread.interrupted()) throw InterruptedException(e.message)
            throw NetworkException("docker daemon $method $path ($display): ${e.message}", e)
        } catch (t: Throwable) {
            closeQuietly(channel)
            throw t
        }
    }

    fun errorOf(method: String, path: String, response: Response): RuntimeException {
        val message = runCatching { response.body.readNBytes(ERROR_BODY_LIMIT).decodeToString().trim() }.getOrDefault("")
        val detail = if (message.isEmpty()) "HTTP ${response.status}" else "HTTP ${response.status}: $message"
        return when (response.status) {
            404 -> NotFoundException("docker daemon $method $path: $detail")
            else -> UnexpectedStatusException("docker daemon $method $path: $detail", response.status)
        }
    }

    private fun openChannel(): SocketChannel = try {
        val channel = when (address) {
            is UnixDomainSocketAddress -> SocketChannel.open(StandardProtocolFamily.UNIX)
            else -> SocketChannel.open()
        }
        try {
            channel.connect(address)
            channel
        } catch (t: Throwable) {
            closeQuietly(channel)
            throw t
        }
    } catch (e: IOException) {
        if (Thread.interrupted()) throw InterruptedException(e.message)
        throw NetworkException("cannot connect to docker daemon at $display: ${e.message}", e)
    }

    companion object {
        private fun closeQuietly(closeable: AutoCloseable) {
            try {
                closeable.close()
            } catch (_: Throwable) {
            }
        }

        private const val BUFFER_SIZE = 64 * 1024
        private const val ERROR_BODY_LIMIT = 16 * 1024

        fun parse(host: String): DockerEngineClient {
            val trimmed = host.trim()
            val uri = URI.create(trimmed)
            val address: SocketAddress = when (uri.scheme?.lowercase()) {
                "unix" -> UnixDomainSocketAddress.of(Path.of(uri.path))

                "tcp", "http" -> {
                    require(!uri.host.isNullOrBlank() && uri.port > 0) { "docker host must include host and port: $host" }
                    InetSocketAddress(uri.host, uri.port)
                }

                else -> throw IllegalArgumentException("unsupported docker host scheme (expected unix:// or tcp://): $host")
            }
            return DockerEngineClient(address, trimmed)
        }

        fun socket(path: Path): DockerEngineClient = DockerEngineClient(UnixDomainSocketAddress.of(path), "unix://$path")

        private fun parseStatus(line: String): Int {
            val parts = line.split(' ', limit = 3)
            require(parts.size >= 2 && parts[0].startsWith("HTTP/")) { "invalid HTTP status line: $line" }
            return parts[1].toIntOrNull() ?: throw IOException("invalid HTTP status code in: $line")
        }

        private fun readHeaders(input: InputStream): Map<String, String> {
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            return headers
        }

        private fun readLine(input: InputStream): String? {
            val buffer = ByteArrayOutputStream(128)
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) return if (buffer.size() == 0) null else buffer.toString(Charsets.ISO_8859_1)
                if (b == '\n'.code) {
                    val bytes = buffer.toByteArray()
                    val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, end, Charsets.ISO_8859_1)
                }
                buffer.write(b)
                prev = b
            }
        }
    }
}

private class ChunkedOutputStream(private val out: OutputStream) : OutputStream() {
    private val single = ByteArray(1)

    override fun write(b: Int) {
        single[0] = b.toByte()
        write(single, 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        out.write("${len.toString(16)}\r\n".encodeToByteArray())
        out.write(b, off, len)
        out.write("\r\n".encodeToByteArray())
    }

    fun finish() {
        out.write("0\r\n\r\n".encodeToByteArray())
        out.flush()
    }
}

private class ChunkedInputStream(private val input: InputStream) : InputStream() {
    private var remaining = 0
    private var eof = false
    private val single = ByteArray(1)

    override fun read(): Int = if (read(single, 0, 1) == -1) -1 else single[0].toInt() and 0xFF

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (eof) return -1
        if (remaining == 0) {
            val sizeLine = readLineAscii() ?: throw EOFException("unexpected EOF in chunked stream")
            val size = sizeLine.substringBefore(';').trim().toInt(16)
            if (size == 0) {
                eof = true
                // consume trailing CRLF
                readLineAscii()
                return -1
            }
            remaining = size
        }
        val n = input.read(b, off, minOf(len, remaining))
        if (n == -1) throw EOFException("unexpected EOF inside HTTP chunk")
        remaining -= n
        if (remaining == 0) {
            // consume CRLF after chunk payload
            val cr = input.read()
            val lf = input.read()
            if (cr != '\r'.code || lf != '\n'.code) {
                // tolerate LF-only
                if (cr != '\n'.code && cr != -1) throw IOException("malformed chunk terminator")
            }
        }
        return n
    }

    private fun readLineAscii(): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }
}

private class BoundedInputStream(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val b = input.read()
        if (b != -1) remaining--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n > 0) remaining -= n
        return n
    }
}
