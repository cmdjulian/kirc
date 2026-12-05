package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.KircException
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
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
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
        val thread = Thread.startVirtualThread {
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
                                "HTTP/1.1 200 OK\r\nContent-Length: 32\r\n\r\n{\"stream\":\"Loaded image: a:1\"}\n"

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
                daemon.load(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)))
                lastRequest.get() shouldBe "POST /images/load HTTP/1.1"
                daemon.remove(ImageReference.parse("alpine:3.21"))
                shouldThrow<NotFoundException> { daemon.remove(ImageReference.parse("missing:latest")) }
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
        val tarBytes = ByteArrayOutputStream().also { out ->
            val ref = ImageReference.parse("alpine:3.21")
            ImageOperations.export(ImageBuilder.image(Platform("linux", "amd64")).source(), ref, out, ArchiveFormat.DOCKER_25)
        }.toByteArray()
        val thread = Thread.startVirtualThread {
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
        val thread = Thread.startVirtualThread {
            try {
                while (true) {
                    serverSocket.accept().use { sock ->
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
            val insecureEnv = mapOf("DOCKER_TLS_VERIFY" to "0", "DOCKER_CERT_PATH" to dir.toString())
            val httpsClient = DockerEngineClient.parse("https://127.0.0.1:$port", insecureEnv)
            httpsClient.request("GET", "/images/alpine%3A3.21/json").use { resp ->
                resp.status shouldBe 200
            }
        } finally {
            serverSocket.close()
            thread.interrupt()
        }
    }
}
