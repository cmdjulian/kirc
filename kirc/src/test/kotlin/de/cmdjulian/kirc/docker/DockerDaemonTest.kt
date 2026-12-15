package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.TestServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory

class DockerDaemonTest {
    @Test
    fun `exists, load, and remove work over a Unix domain socket`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker.sock")
        val lastRequest = AtomicReference<String>()
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val tarBytes = ByteArrayOutputStream().also { out ->
            val ref = ImageReference.parse("alpine:3.21")
            ImageOperations.export(ImageBuilder.image(Platform("linux", "amd64")).source(), ref, out, ArchiveFormat.DOCKER_25)
        }.toByteArray()
        val thread = Thread.ofPlatform().daemon().start {
            try {
                while (true) {
                    val client = server.accept()
                    client.use { ch ->
                        val input = Channels.newInputStream(ch).bufferedReader()
                        val requestLine = input.readLine() ?: return@use
                        lastRequest.set(requestLine)
                        var isChunked = false
                        while (true) {
                            val h = input.readLine() ?: break
                            if (h.isEmpty()) break
                            if (h.equals("Transfer-Encoding: chunked", ignoreCase = true)) isChunked = true
                        }
                        if (isChunked) {
                            while (true) {
                                val sizeLine = input.readLine() ?: break
                                val size = sizeLine.trim().toInt(16)
                                if (size == 0) {
                                    input.readLine()
                                    break
                                }
                                repeat(size) { input.read() }
                                input.readLine()
                            }
                        }
                        val response = when {
                            requestLine.startsWith("GET /images/alpine%3A3.21/json") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}"

                            requestLine.startsWith("GET /images/missing%3Alatest/json") ->
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"

                            requestLine.startsWith("GET /images/alpine%3A3.21/get") -> null

                            requestLine.startsWith("GET /images/error%3Alatest/json") ->
                                "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 4\r\n\r\nfail"

                            requestLine.startsWith("POST /images/load") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 31\r\n\r\n{\"stream\":\"Loaded image: a:1\"}\n"

                            requestLine.startsWith("DELETE /images/alpine%3A3.21") ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n[]"

                            else ->
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                        }
                        val out = Channels.newOutputStream(ch)
                        if (response == null) {
                            val hex = tarBytes.size.toString(16)
                            out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n$hex\r\n".encodeToByteArray())
                            out.write(tarBytes)
                            out.write("\r\n0\r\n\r\n".encodeToByteArray())
                        } else {
                            out.write(response.encodeToByteArray())
                        }
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                daemon.exists(ImageReference.parse("alpine:3.21")).shouldBeTrue()
                daemon.exists(ImageReference.parse("missing:latest")).shouldBeFalse()
                shouldThrow<UnexpectedStatusException> {
                    daemon.exists(ImageReference.parse("error:latest"))
                }.statusCode shouldBe 500
                daemon.source(ImageReference.parse("alpine:3.21")).use { src ->
                    src.root().size shouldBe src.manifest(src.root()).size.toLong()
                }
                daemon.load(ImageBuilder.image(Platform("linux", "amd64")).source(), ImageReference.parse("alpine:3.21"))
                daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)))
                lastRequest.get() shouldBe "POST /images/load HTTP/1.1"
                daemon.remove(ImageReference.parse("alpine:3.21"), force = true)
                shouldThrow<NotFoundException> { daemon.remove(ImageReference.parse("missing:latest")) }
            }
            DockerDaemon.connect(socketPath).let { closed ->
                closed.close()
                shouldThrow<IllegalStateException> { closed.exists(ImageReference.parse("alpine:3.21")) }
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    @Test
    fun `load surfaces errorDetail from daemon stream`(@TempDir dir: Path) {
        val socketPath = dir.resolve("docker-err.sock")
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
            bind(UnixDomainSocketAddress.of(socketPath))
        }
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { ch ->
                    val input = Channels.newInputStream(ch).bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    while (true) {
                        val sizeLine = input.readLine() ?: break
                        val size = sizeLine.trim().toInt(16)
                        if (size == 0) break
                        repeat(size) { input.read() }
                        input.readLine()
                    }
                    val body = "{\"errorDetail\":{\"message\":\"invalid tar\"},\"error\":\"invalid tar\"}\n"
                    val out = Channels.newOutputStream(ch)
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body").encodeToByteArray())
                    out.flush()
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            DockerDaemon.connect(socketPath).use { daemon ->
                shouldThrow<KircException> {
                    daemon.load(ByteArrayInputStream(byteArrayOf(1, 2)))
                }
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    @Test
    fun `DockerEngineClient honors DOCKER_TLS_VERIFY and DOCKER_CERT_PATH for mTLS`(@TempDir dir: Path) {
        val ks = TestServer.keyStore("server.p12")
        val cert = ks.getCertificate("server")
        val key = ks.getKey("server", "changeit".toCharArray())
        val enc = Base64.getMimeEncoder(64, "\n".toByteArray())
        val certPem = "-----BEGIN CERTIFICATE-----\n${enc.encodeToString(cert.encoded)}\n-----END CERTIFICATE-----\n"
        val keyPem = "-----BEGIN PRIVATE KEY-----\n${enc.encodeToString(key.encoded)}\n-----END PRIVATE KEY-----\n"
        Files.writeString(dir.resolve("ca.pem"), certPem)
        Files.writeString(dir.resolve("cert.pem"), certPem)
        Files.writeString(dir.resolve("key.pem"), keyPem)

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, "changeit".toCharArray())
        }
        val ts = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("client", cert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ts) }
        val sslCtx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, tmf.trustManagers, null) }

        val serverSocket = (sslCtx.serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply {
            needClientAuth = true
        }
        val port = serverSocket.localPort
        val thread = Thread.ofPlatform().daemon().start {
            try {
                while (true) {
                    serverSocket.accept().use { sock ->
                        drainHttpRequest(sock.inputStream)
                        sock.outputStream.apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".encodeToByteArray())
                            flush()
                        }
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            val env = mapOf("DOCKER_TLS_VERIFY" to "1", "DOCKER_CERT_PATH" to dir.toString())
            val client = DockerEngineClient.parse("tcp://127.0.0.1:$port", env)
            client.request("GET", "/images/alpine%3A3.21/json").use { resp ->
                resp.status shouldBe 200
            }
            client.request("POST", "/images/load", "application/x-tar") { out ->
                out.write("payload".encodeToByteArray())
            }.use { resp ->
                resp.status shouldBe 200
            }
            val insecureEnv = mapOf("DOCKER_TLS_VERIFY" to "0", "DOCKER_CERT_PATH" to dir.toString())
            val httpsClient = DockerEngineClient.parse("https://127.0.0.1:$port", insecureEnv)
            httpsClient.request("GET", "/images/alpine%3A3.21/json").use { resp ->
                resp.status shouldBe 200
            }
            // PKCS#1 RSA PRIVATE KEY wrapping round-trip
            val rsaKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
            val pkcs1 = rsaKey.encoded.copyOfRange(26, rsaKey.encoded.size)
            val rsaPem = "-----BEGIN RSA PRIVATE KEY-----\n${enc.encodeToString(pkcs1)}\n-----END RSA PRIVATE KEY-----\n"
            Files.writeString(dir.resolve("key.pem"), rsaPem)
            DockerEngineClient.parse("tcp://127.0.0.1:$port", env)
            shouldThrow<IllegalArgumentException> { DockerEngineClient.parse("ftp://127.0.0.1:$port") }
            shouldThrow<IllegalArgumentException> { DockerEngineClient.parse("tcp://localhost") }
        } finally {
            serverSocket.close()
            thread.interrupt()
        }
    }

    // W68: java.net.URI has no host for a name with '_' (a compose service), so parse rejected it as hostless.
    @Test
    fun `DockerEngineClient accepts a docker host name with an underscore`() {
        val address = DockerEngineClient.parse("tcp://my_docker:2375", emptyMap()).address as InetSocketAddress
        address.hostString shouldBe "my_docker"
        address.port shouldBe 2375
        val withPath = DockerEngineClient.parse("http://ci_dind_1:2376/", emptyMap()).address as InetSocketAddress
        withPath.hostString shouldBe "ci_dind_1"
        withPath.port shouldBe 2376
        val ipv6 = DockerEngineClient.parse("tcp://[::1]:2375", emptyMap()).address as InetSocketAddress
        ipv6.port shouldBe 2375

        shouldThrow<IllegalArgumentException> { DockerEngineClient.parse("tcp://my_docker", emptyMap()) }
            .message shouldBe "docker host must include a port: tcp://my_docker"
        shouldThrow<IllegalArgumentException> { DockerEngineClient.parse("tcp://my_docker:x", emptyMap()) }
        shouldThrow<IllegalArgumentException> { DockerEngineClient.parse("tcp://:2375", emptyMap()) }
            .message shouldBe "docker host must include a host name: tcp://:2375"
    }

    @Test
    fun `DockerDaemon connects over plain tcp`() {
        // a platform thread with timeouts: a stalled mock server fails fast instead of hanging the test
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val port = server.localPort
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    val input = sock.inputStream.bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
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
            DockerDaemon.connect("tcp://127.0.0.1:$port").use { daemon ->
                daemon.exists(ImageReference.parse("alpine:3.21")).shouldBeTrue()
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    @Test
    fun `DockerEngineClient handles chunked streams, error statuses, and edge cases`(@TempDir emptyDir: Path) {
        val server = ServerSocket(0)
        val port = server.localPort
        val responses = ArrayDeque<String>(
            listOf(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5;ext=1\r\nhello\r\n1\r\n!\r\n0\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok",
                "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\n\r\nnot found",
                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n",
                "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 4\r\n\r\nboom",
            ),
        )
        val thread = Thread.ofPlatform().daemon().start {
            try {
                while (!server.isClosed) {
                    val raw = synchronized(responses) { responses.removeFirstOrNull() } ?: break
                    server.accept().use { sock ->
                        drainHttpRequest(sock.inputStream)
                        sock.outputStream.apply {
                            write(raw.encodeToByteArray())
                            flush()
                        }
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            val client = DockerEngineClient.parse("http://127.0.0.1:$port")
            client.request("POST", "/images/load", "application/x-tar") { out ->
                out.write('x'.code)
                out.write(ByteArray(0))
            }.use { resp ->
                resp.body.read(ByteArray(4), 0, 0) shouldBe 0
                val bytes = ByteArrayOutputStream()
                while (true) {
                    val b = resp.body.read()
                    if (b == -1) break
                    bytes.write(b)
                }
                bytes.toByteArray().decodeToString() shouldBe "hello!"
                resp.body.read() shouldBe -1
            }

            client.request("GET", "/_ping").use { resp ->
                resp.body.read(ByteArray(4), 0, 0) shouldBe 0
                resp.body.read().toChar() shouldBe 'o'
                resp.body.read().toChar() shouldBe 'k'
                resp.body.read() shouldBe -1
            }

            val daemon = DockerDaemon.connect("http://127.0.0.1:$port")
            val ref = ImageReference.parse("alpine:3.21")
            shouldThrow<UnexpectedStatusException> { daemon.exists(ref) }
            shouldThrow<NotFoundException> { daemon.remove(ref) }
            shouldThrow<NotFoundException> { daemon.source(ref) }
            shouldThrow<UnexpectedStatusException> { daemon.load(ByteArrayInputStream(byteArrayOf(1))) }

            val closedPort = ServerSocket(0).use { it.localPort }
            shouldThrow<NetworkException> { DockerDaemon.connect("tcp://127.0.0.1:$closedPort").exists(ref) }

            DockerEngineClient.parse(
                "https://127.0.0.1:$port",
                mapOf("DOCKER_TLS_VERIFY" to "1", "DOCKER_CERT_PATH" to emptyDir.toString()),
            )
            Files.writeString(emptyDir.resolve("cert.pem"), "")
            Files.writeString(emptyDir.resolve("key.pem"), "not-a-pem")
            shouldThrow<IllegalArgumentException> {
                DockerEngineClient.parse(
                    "https://127.0.0.1:$port",
                    mapOf("DOCKER_CERT_PATH" to emptyDir.toString()),
                )
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    private fun drainHttpRequest(input: InputStream) {
        val headerBuf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) break
            headerBuf.write(b)
            if (prev == '\n'.code && b == '\n'.code) break
            if (headerBuf.toString().endsWith("\r\n\r\n")) break
            prev = b
        }
        if (headerBuf.toString().contains("Transfer-Encoding: chunked", ignoreCase = true)) {
            val bodyBuf = ByteArrayOutputStream()
            while (!bodyBuf.toString().endsWith("0\r\n\r\n")) {
                val b = input.read()
                if (b == -1) break
                bodyBuf.write(b)
            }
        }
    }
}
