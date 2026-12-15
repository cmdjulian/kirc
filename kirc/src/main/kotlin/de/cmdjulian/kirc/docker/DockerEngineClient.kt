package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnexpectedStatusException
import nl.altindag.ssl.SSLFactory
import nl.altindag.ssl.exception.GenericSecurityException
import nl.altindag.ssl.pem.util.PemUtils
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.net.UnknownHostException
import java.nio.channels.Channels
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Minimal streaming HTTP/1.1 client over a Docker Engine socket (`unix://` via [UnixDomainSocketAddress] or `tcp://` /
 * `http://` / `https://` via [InetSocketAddress], honoring `DOCKER_TLS_VERIFY` and `DOCKER_CERT_PATH`).
 * Pure JDK 21 NIO, native-image safe.
 */
internal class DockerEngineClient private constructor(
    internal val address: SocketAddress,
    private val display: String,
    private val sslContext: SSLContext? = null,
    private val tlsVerify: Boolean = true,
) {
    class Response(val status: Int, val headers: Map<String, String>, val body: InputStream, private val connection: AutoCloseable) :
        AutoCloseable {
        override fun close() {
            try {
                body.close()
            } finally {
                connection.close()
            }
        }
    }

    private data class OpenConnection(val input: InputStream, val output: OutputStream, val closeable: AutoCloseable)

    @Throws(InterruptedException::class)
    fun request(method: String, path: String, contentType: String? = null, body: ((OutputStream) -> Unit)? = null): Response {
        if (Thread.interrupted()) throw InterruptedException()
        val conn = openConnection()
        try {
            val out = conn.output
            val header = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: localhost\r\n")
                append("Connection: close\r\n")
                if (contentType != null) append("Content-Type: ").append(contentType).append("\r\n")
                if (body != null) append("Transfer-Encoding: chunked\r\n")
                append("\r\n")
            }
            out.write(header.encodeToByteArray())
            var socketWriteFailure: IOException? = null
            if (body != null) {
                var writeFailed = false
                val trackedOut = object : FilterOutputStream(out) {
                    override fun write(b: Int) = try {
                        out.write(b)
                    } catch (e: IOException) {
                        writeFailed = true
                        throw e
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) = try {
                        out.write(b, off, len)
                    } catch (e: IOException) {
                        writeFailed = true
                        throw e
                    }

                    override fun flush() = try {
                        out.flush()
                    } catch (e: IOException) {
                        writeFailed = true
                        throw e
                    }
                }
                try {
                    val chunked = ChunkedOutputStream(trackedOut)
                    body(chunked)
                    chunked.finish()
                    trackedOut.flush()
                } catch (e: ClosedByInterruptException) {
                    throw e
                } catch (e: IOException) {
                    if (!writeFailed || Thread.currentThread().isInterrupted) throw e
                    socketWriteFailure = e
                }
            } else {
                out.flush()
            }

            val input = BufferedInputStream(conn.input, BUFFER_SIZE)
            val statusLine = try {
                readLine(input)
            } catch (readEx: IOException) {
                socketWriteFailure?.let {
                    it.addSuppressed(readEx)
                    throw it
                }
                throw readEx
            } ?: socketWriteFailure?.let { throw it } ?: throw EOFException("unexpected EOF reading status line from $display")
            val status = parseStatus(statusLine)
            val headers = readHeaders(input)
            val contentLength = headers["content-length"]?.toLongOrNull()
            val responseStream = when {
                headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> ChunkedInputStream(input)
                contentLength != null -> BoundedInputStream(input, contentLength)
                else -> input
            }
            return Response(status, headers, responseStream, conn.closeable)
        } catch (e: ClosedByInterruptException) {
            closeQuietly(conn.closeable)
            throw InterruptedException(e.message).apply { initCause(e) }
        } catch (e: IOException) {
            closeQuietly(conn.closeable)
            if (Thread.interrupted()) throw InterruptedException(e.message).apply { initCause(e) }
            throw NetworkException("docker daemon $method $path ($display): ${e.message}", e)
        } catch (t: Throwable) {
            closeQuietly(conn.closeable)
            throw t
        }
    }

    fun errorOf(method: String, path: String, response: Response): RuntimeException {
        val message = try {
            response.body.readNBytes(ERROR_BODY_LIMIT).decodeToString().trim()
        } catch (e: ClosedByInterruptException) {
            throw InterruptedException(e.message).apply { initCause(e) }
        } catch (e: IOException) {
            if (Thread.interrupted()) throw InterruptedException(e.message).apply { initCause(e) }
            ""
        }
        val detail = if (message.isEmpty()) "HTTP ${response.status}" else "HTTP ${response.status}: $message"
        return when (response.status) {
            404 -> NotFoundException("docker daemon $method $path: $detail")
            else -> UnexpectedStatusException("docker daemon $method $path: $detail", response.status)
        }
    }

    private fun openConnection(): OpenConnection = try {
        val inet = address as? InetSocketAddress
        if (sslContext != null && inet != null) {
            openTlsConnection(sslContext, inet)
        } else {
            openPlainConnection()
        }
    } catch (e: ClosedByInterruptException) {
        throw InterruptedException(e.message).apply { initCause(e) }
    } catch (e: IOException) {
        if (Thread.interrupted()) throw InterruptedException(e.message).apply { initCause(e) }
        throw NetworkException("cannot connect to docker daemon at $display: ${e.message}", e)
    }

    private fun openTlsConnection(context: SSLContext, inet: InetSocketAddress): OpenConnection {
        val socket = context.socketFactory.createSocket(inet.hostString, inet.port) as SSLSocket
        try {
            if (tlsVerify) {
                socket.sslParameters = socket.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
            }
            socket.startHandshake()
            return OpenConnection(socket.inputStream, socket.outputStream, socket)
        } catch (t: Throwable) {
            closeQuietly(socket)
            throw t
        }
    }

    private fun openPlainConnection(): OpenConnection {
        // the name is resolved for each connection, so a DNS failure or change is seen when it happens, not frozen
        val target = when (address) {
            is InetSocketAddress -> InetSocketAddress(address.hostString, address.port).also {
                if (it.isUnresolved) throw UnknownHostException(address.hostString)
            }

            else -> address
        }
        val channel = when (target) {
            is UnixDomainSocketAddress -> SocketChannel.open(StandardProtocolFamily.UNIX)
            else -> SocketChannel.open()
        }
        try {
            channel.connect(target)
            return OpenConnection(Channels.newInputStream(channel), Channels.newOutputStream(channel), channel)
        } catch (t: Throwable) {
            closeQuietly(channel)
            throw t
        }
    }

    companion object {
        private fun closeQuietly(closeable: AutoCloseable) {
            try {
                closeable.close()
            } catch (_: Throwable) {
            }
        }

        private const val BUFFER_SIZE = 64 * 1024
        private const val MAX_PORT = 65535

        /** A host name with Docker's characters (including `_`) and an optional port, or nothing before the port. */
        private val AUTHORITY = Regex("[A-Za-z0-9._-]*(:[0-9]*)?")
        private const val ERROR_BODY_LIMIT = 16 * 1024

        fun parse(host: String, env: Map<String, String> = System.getenv()): DockerEngineClient {
            val trimmed = host.trim()
            val uri = URI.create(trimmed)
            val scheme = uri.scheme?.lowercase()
            val address: SocketAddress = when (scheme) {
                "unix" -> UnixDomainSocketAddress.of(Path.of(uri.path))

                "tcp", "http", "https" -> tcpAddress(uri, host)

                else -> throw IllegalArgumentException(
                    "unsupported docker host scheme (expected unix://, tcp://, http://, or https://): $host",
                )
            }
            if (scheme == "unix") {
                return DockerEngineClient(address, trimmed)
            }
            val tlsVerifyEnv = env["DOCKER_TLS_VERIFY"]?.trim()
            val explicitVerify = tlsVerifyEnv == "1" || tlsVerifyEnv.equals("true", ignoreCase = true)
            val certPathRaw = env["DOCKER_CERT_PATH"]?.takeIf { it.isNotBlank() }
            val useTls = scheme == "https" || explicitVerify || certPathRaw != null
            if (!useTls) {
                return DockerEngineClient(address, trimmed)
            }
            val verify = if (tlsVerifyEnv != null) explicitVerify else (scheme == "https")
            val certDir = certPathRaw?.let { Path.of(it) }
                ?: Path.of(System.getProperty("user.home"), ".docker").takeIf { Files.isDirectory(it) }
            val sslContext = buildDockerSslContext(certDir, verify)
            return DockerEngineClient(address, trimmed, sslContext, verify)
        }

        /**
         * The host and port of [uri]. java.net.URI follows RFC 2396 and has no host for a name with `_` (a compose or CI
         * service like `my_docker`), which Docker accepts; such an authority is split at its last `:` instead.
         */
        private fun tcpAddress(uri: URI, host: String): InetSocketAddress {
            val (name, port) = if (uri.host != null) {
                uri.host to uri.port
            } else {
                val authority = uri.rawAuthority.orEmpty()
                require(AUTHORITY.matches(authority)) { "docker host must be host:port: $host" }
                val colon = authority.lastIndexOf(':')
                if (colon < 0) authority to -1 else authority.substring(0, colon) to (authority.substring(colon + 1).toIntOrNull() ?: -1)
            }
            require(name.isNotBlank()) { "docker host must include a host name: $host" }
            require(port in 1..MAX_PORT) { "docker host must include a port: $host" }
            return InetSocketAddress.createUnresolved(name, port)
        }

        private fun buildDockerSslContext(certDir: Path?, verify: Boolean): SSLContext {
            val builder = SSLFactory.builder()
            if (!verify) {
                builder.withTrustingAllCertificatesWithoutValidation()
            } else {
                val caFile = certDir?.resolve("ca.pem")?.takeIf { Files.isRegularFile(it) }
                if (caFile != null) {
                    val trustManager = try {
                        PemUtils.loadTrustMaterial(caFile)
                    } catch (e: GenericSecurityException) {
                        throw IllegalArgumentException(e.message, e)
                    }
                    builder.withTrustMaterial(trustManager)
                } else {
                    builder.withDefaultTrustMaterial()
                }
            }
            if (certDir != null) {
                val certFile = certDir.resolve("cert.pem").takeIf { Files.isRegularFile(it) }
                val keyFile = certDir.resolve("key.pem").takeIf { Files.isRegularFile(it) }
                if (certFile != null && keyFile != null) {
                    val keyManager = try {
                        PemUtils.loadIdentityMaterial(certFile, keyFile)
                    } catch (e: GenericSecurityException) {
                        throw IllegalArgumentException(e.message, e)
                    }
                    builder.withIdentityMaterial(keyManager)
                }
            }
            return builder.build().sslContext
        }

        fun socket(path: Path): DockerEngineClient = DockerEngineClient(UnixDomainSocketAddress.of(path), "unix://$path")

        private fun parseStatus(line: String): Int {
            val parts = line.split(' ', limit = 3)
            if (parts.size < 2 || !parts[0].startsWith("HTTP/")) throw IOException("invalid HTTP status line: $line")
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

    private fun isHexSizeField(sizeField: String): Boolean =
        sizeField.isNotEmpty() && sizeField.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (eof) return -1
        if (remaining == 0) {
            val sizeLine = readLineAscii() ?: throw EOFException("unexpected EOF in chunked stream")
            val sizeField = sizeLine.substringBefore(';').trim()
            // toInt(16) alone accepts a leading sign; a negative size would later blow up as an
            // IndexOutOfBoundsException in read(), escaping every IOException mapping.
            if (!isHexSizeField(sizeField)) {
                throw IOException("malformed chunk size: $sizeLine")
            }
            val size = try {
                sizeField.toInt(16)
            } catch (e: NumberFormatException) {
                throw IOException("malformed chunk size: $sizeLine", e)
            }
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

/** A `Content-Length` body: an end of [input] before [remaining] bytes were read is an [EOFException], not a clean end. */
private class BoundedInputStream(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val b = input.read()
        if (b == -1) throw truncated()
        remaining--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n == -1) throw truncated()
        if (n > 0) remaining -= n
        return n
    }

    private fun truncated() = EOFException("unexpected EOF: $remaining bytes of Content-Length body missing")
}
