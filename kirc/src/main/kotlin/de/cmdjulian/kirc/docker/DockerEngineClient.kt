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
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Minimal streaming HTTP/1.1 client over a Docker Engine socket (`unix://` via [UnixDomainSocketAddress] or `tcp://` /
 * `http://` / `https://` via [InetSocketAddress], honoring `DOCKER_TLS_VERIFY` and `DOCKER_CERT_PATH`).
 * Pure JDK 21 NIO, native-image safe.
 */
internal class DockerEngineClient private constructor(
    private val address: SocketAddress,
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
            if (body != null) {
                val chunked = ChunkedOutputStream(out)
                body(chunked)
                chunked.finish()
            }
            out.flush()

            val input = BufferedInputStream(conn.input, BUFFER_SIZE)
            val statusLine = readLine(input) ?: throw EOFException("unexpected EOF reading status line from $display")
            val status = parseStatus(statusLine)
            val headers = readHeaders(input)
            val contentLength = headers["content-length"]?.toLongOrNull()
            val responseStream = when {
                headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true -> ChunkedInputStream(input)
                contentLength != null -> BoundedInputStream(input, contentLength)
                else -> input
            }
            return Response(status, headers, responseStream, conn.closeable)
        } catch (e: InterruptedIOException) {
            closeQuietly(conn.closeable)
            throw InterruptedException(e.message)
        } catch (e: IOException) {
            closeQuietly(conn.closeable)
            if (Thread.interrupted()) throw InterruptedException(e.message)
            throw NetworkException("docker daemon $method $path ($display): ${e.message}", e)
        } catch (t: Throwable) {
            closeQuietly(conn.closeable)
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

    private fun openConnection(): OpenConnection = try {
        val inet = address as? InetSocketAddress
        if (sslContext != null && inet != null) {
            val socket = sslContext.socketFactory.createSocket(inet.hostString, inet.port) as SSLSocket
            try {
                if (tlsVerify) {
                    socket.sslParameters = socket.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                    }
                }
                socket.startHandshake()
                OpenConnection(socket.inputStream, socket.outputStream, socket)
            } catch (t: Throwable) {
                closeQuietly(socket)
                throw t
            }
        } else {
            val channel = when (address) {
                is UnixDomainSocketAddress -> SocketChannel.open(StandardProtocolFamily.UNIX)
                else -> SocketChannel.open()
            }
            try {
                channel.connect(address)
                OpenConnection(Channels.newInputStream(channel), Channels.newOutputStream(channel), channel)
            } catch (t: Throwable) {
                closeQuietly(channel)
                throw t
            }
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

        fun parse(host: String, env: Map<String, String> = System.getenv()): DockerEngineClient {
            val trimmed = host.trim()
            val uri = URI.create(trimmed)
            val scheme = uri.scheme?.lowercase()
            val address: SocketAddress = when (scheme) {
                "unix" -> UnixDomainSocketAddress.of(Path.of(uri.path))

                "tcp", "http", "https" -> {
                    require(!uri.host.isNullOrBlank() && uri.port > 0) { "docker host must include host and port: $host" }
                    InetSocketAddress(uri.host, uri.port)
                }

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

        private fun buildDockerSslContext(certDir: Path?, verify: Boolean): SSLContext {
            val trustManagers: Array<TrustManager>? = if (!verify) {
                arrayOf(TrustAllManager)
            } else {
                val caFile = certDir?.resolve("ca.pem")?.takeIf { Files.isRegularFile(it) }
                if (caFile != null) {
                    val cf = CertificateFactory.getInstance("X.509")
                    val certs = Files.newInputStream(caFile).use { cf.generateCertificates(it) }
                    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                        load(null, null)
                        certs.forEachIndexed { idx, cert -> setCertificateEntry("ca-$idx", cert) }
                    }
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                        init(trustStore)
                    }.trustManagers
                } else {
                    null
                }
            }
            val keyManagers: Array<KeyManager>? = if (certDir != null) {
                val certFile = certDir.resolve("cert.pem").takeIf { Files.isRegularFile(it) }
                val keyFile = certDir.resolve("key.pem").takeIf { Files.isRegularFile(it) }
                if (certFile != null && keyFile != null) {
                    loadClientKeyManagers(certFile, keyFile)
                } else {
                    null
                }
            } else {
                null
            }
            return SSLContext.getInstance("TLS").apply { init(keyManagers, trustManagers, SecureRandom()) }
        }

        private fun loadClientKeyManagers(certFile: Path, keyFile: Path): Array<KeyManager> {
            val cf = CertificateFactory.getInstance("X.509")
            val certs = Files.newInputStream(certFile).use { cf.generateCertificates(it) }.toTypedArray()
            val key = loadPrivateKey(Files.readString(keyFile))
            val ks = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("docker", key, CharArray(0), certs)
            }
            return KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, CharArray(0))
            }.keyManagers
        }

        private fun loadPrivateKey(pem: String): PrivateKey {
            val pkcs8 = extractPemDer(pem, "PRIVATE KEY")
            if (pkcs8 != null) {
                return parsePkcs8Key(pkcs8)
            }
            val pkcs1 = extractPemDer(pem, "RSA PRIVATE KEY")
            if (pkcs1 != null) {
                return parsePkcs8Key(wrapPkcs1InPkcs8(pkcs1))
            }
            throw IllegalArgumentException("unsupported private key PEM format (expected PRIVATE KEY or RSA PRIVATE KEY)")
        }

        private fun parsePkcs8Key(der: ByteArray): PrivateKey {
            val spec = PKCS8EncodedKeySpec(der)
            for (alg in listOf("RSA", "EC")) {
                try {
                    return KeyFactory.getInstance(alg).generatePrivate(spec)
                } catch (_: Exception) {
                }
            }
            throw IllegalArgumentException("unable to decode PKCS#8 private key (tried RSA, EC)")
        }

        private fun extractPemDer(pem: String, label: String): ByteArray? {
            val begin = "-----BEGIN $label-----"
            val end = "-----END $label-----"
            val startIdx = pem.indexOf(begin)
            if (startIdx < 0) return null
            val endIdx = pem.indexOf(end, startIdx + begin.length)
            if (endIdx < 0) return null
            val base64 = pem.substring(startIdx + begin.length, endIdx).replace(Regex("\\s+"), "")
            return Base64.getDecoder().decode(base64)
        }

        private fun wrapPkcs1InPkcs8(pkcs1: ByteArray): ByteArray {
            val algId = byteArrayOf(
                0x30, 0x0d,
                0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01,
                0x05, 0x00,
            )
            val octetHeader = derTagAndLength(0x04, pkcs1.size)
            val version = byteArrayOf(0x02, 0x01, 0x00)
            val bodyLen = version.size + algId.size + octetHeader.size + pkcs1.size
            val seqHeader = derTagAndLength(0x30, bodyLen)
            return seqHeader + version + algId + octetHeader + pkcs1
        }

        private fun derTagAndLength(tag: Int, len: Int): ByteArray = when {
            len < 128 -> byteArrayOf(tag.toByte(), len.toByte())
            len < 256 -> byteArrayOf(tag.toByte(), 0x81.toByte(), len.toByte())
            else -> byteArrayOf(tag.toByte(), 0x82.toByte(), (len shr 8).toByte(), len.toByte())
        }

        private object TrustAllManager : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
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
