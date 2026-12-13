package de.cmdjulian.kirc.transport

import com.sun.net.httpserver.HttpExchange
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEqualIgnoringCase
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.time.Duration
import java.util.SplittableRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

/**
 * The contract every [HttpTransport] must fulfil. Subclasses provide the transport under test.
 */
@Timeout(120)
abstract class HttpTransportContract {
    /** A transport with default settings. */
    abstract fun transport(): HttpTransport

    /** A transport trusting only the certificates in [trustStore]. */
    abstract fun transport(trustStore: KeyStore): HttpTransport

    /** A transport accepting any certificate and host name. */
    abstract fun insecureTransport(): HttpTransport

    private val closeables = ArrayList<AutoCloseable>()

    protected fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    private val server by lazy { TestServer.http().closeLater() }
    private val client by lazy { transport().closeLater() }

    @AfterEach
    fun closeAll() {
        closeables.asReversed().forEach { it.close() }
    }

    @Test
    fun `returns status, multi-value headers and body`() {
        server.handler = { it.respond(201, "hello", "X-Multi" to "a", "X-Multi" to "b", "Content-Type" to "text/plain") }

        client.execute(HttpRequest("GET", server.uri("/v2/"))).use { response ->
            response.status shouldBe 201
            response.headers.values("x-multi").shouldContainExactly("a", "b")
            response.headers["CONTENT-TYPE"] shouldBe "text/plain"
            response.body.readAllBytes().decodeToString() shouldBe "hello"
        }
    }

    @Test
    fun `sends method, multi-value headers and content type`() {
        server.handler = { it.respond(204) }
        val headers = Headers.builder().add("Accept", "a").add("accept", "b").add("X-One", "1").build()
        val body = RequestBody.Bytes("{}".encodeToByteArray(), "application/json")

        client.execute(HttpRequest("PUT", server.uri("/v2/x?q=1"), headers, body)).close()

        val request = server.requests.single()
        request.method shouldBe "PUT"
        request.uri.toString() shouldBe "/v2/x?q=1"
        request.headers.values("Accept").shouldContainExactly("a", "b")
        request.headers["X-One"] shouldBe "1"
        request.headers["Content-Type"] shouldBe "application/json"
        request.headers["Content-Length"] shouldBe "2"
    }

    @Test
    fun `explicit content type header wins over the body content type`() {
        server.handler = { it.respond(204) }
        val body = RequestBody.Bytes(byteArrayOf(1), "application/octet-stream")

        client.execute(HttpRequest("PUT", server.uri("/x"), Headers.of("content-type", "text/plain"), body)).close()

        server.requests.single().headers.values("Content-Type").shouldContainExactly("text/plain")
    }

    @Test
    fun `uses HTTP 1_1 without upgrade`() {
        server.handler = { it.respond(200) }

        client.execute(HttpRequest("GET", server.uri("/"))).close()

        server.requests.single().protocol shouldBe "HTTP/1.1"
        server.requests.single().headers.contains("Upgrade").shouldBeFalse()
    }

    @Test
    fun `does not follow redirects`() {
        server.handler = { it.respond(307, "", "Location" to "/elsewhere") }

        client.execute(HttpRequest("GET", server.uri("/start"))).use { response ->
            response.status shouldBe 307
            response.headers["Location"] shouldBe "/elsewhere"
        }
        server.requests shouldHaveSize 1
    }

    @Test
    fun `returns error responses without retrying`() {
        server.handler = { it.respond(503, "busy") }

        client.execute(HttpRequest("GET", server.uri("/"))).use { it.status shouldBe 503 }

        server.requests shouldHaveSize 1
    }

    @Test
    fun `HEAD has an empty body`() {
        server.handler = {
            it.responseHeaders.add("Content-Length", "1234")
            it.sendResponseHeaders(200, -1)
        }

        client.execute(HttpRequest("HEAD", server.uri("/blob"))).use { response ->
            response.status shouldBe 200
            response.headers["Content-Length"] shouldBe "1234"
            response.body.readAllBytes().shouldBeEmpty()
        }
    }

    @Test
    fun `streams a large download without buffering it`() {
        val size = 160L * 1024 * 1024
        val written = AtomicLong()
        server.handler = { exchange ->
            exchange.sendResponseHeaders(200, size)
            exchange.responseBody.use { out ->
                Generated(size).forEachChunk { chunk, length ->
                    out.write(chunk, 0, length)
                    written.addAndGet(length.toLong())
                }
            }
        }
        val runtime = Runtime.getRuntime()
        @Suppress("ExplicitGarbageCollectionCall")
        System.gc()
        val usedBefore = runtime.totalMemory() - runtime.freeMemory()

        client.execute(HttpRequest("GET", server.uri("/blob"))).use { response ->
            val crc = CRC32()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            fun readSome(limit: Long) {
                while (total < limit) {
                    val n = response.body.read(buffer)
                    if (n < 0) break
                    crc.update(buffer, 0, n)
                    total += n
                }
            }
            readSome(1024 * 1024)
            Thread.sleep(500)
            // The server can only be ahead by what the socket buffers and the transport's small queue hold.
            written.get() shouldBeLessThan 48L * 1024 * 1024
            readSome(size / 2)
            @Suppress("ExplicitGarbageCollectionCall")
            System.gc()
            val usedHalfway = runtime.totalMemory() - runtime.freeMemory()
            usedHalfway - usedBefore shouldBeLessThan 64L * 1024 * 1024
            readSome(Long.MAX_VALUE)
            total shouldBe size
            crc.value shouldBe Generated(size).crc()
        }
    }

    @Test
    fun `streams an upload with known length`() {
        val size = 48L * 1024 * 1024
        val received = receiveUploads()

        val body = RequestBody.Stream(size, { Generated(size).inputStream() }, "application/octet-stream")
        client.execute(HttpRequest("PATCH", server.uri("/upload"), Headers.EMPTY, body)).close()

        val request = server.requests.single()
        request.headers["Content-Length"] shouldBe size.toString()
        request.headers["Transfer-Encoding"].shouldBeNull()
        received.get() shouldBe ReceivedBody(size, Generated(size).crc())
    }

    @Test
    fun `streams an upload with unknown length chunked`() {
        val size = 24L * 1024 * 1024 + 17
        val received = receiveUploads()

        val body = RequestBody.Stream(null, { Generated(size).inputStream() })
        client.execute(HttpRequest("PATCH", server.uri("/upload"), Headers.EMPTY, body)).close()

        val request = server.requests.single()
        request.headers["Transfer-Encoding"] shouldBeEqualIgnoringCase "chunked"
        request.headers["Content-Length"].shouldBeNull()
        received.get() shouldBe ReceivedBody(size, Generated(size).crc())
    }

    @Test
    fun `uploads a file`() {
        val size = 3L * 1024 * 1024 + 5
        val file = Files.createTempFile("kirc-upload", ".bin")
        try {
            Generated(size).inputStream().use { Files.copy(it, file, StandardCopyOption.REPLACE_EXISTING) }
            val received = receiveUploads()

            client.execute(HttpRequest("PUT", server.uri("/upload"), Headers.EMPTY, RequestBody.File(file))).close()

            server.requests.single().headers["Content-Length"] shouldBe size.toString()
            received.get() shouldBe ReceivedBody(size, Generated(size).crc())
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `sends a stream body again on every attempt`() {
        val received = receiveUploads()
        val body = RequestBody.Stream(5, { "hello".byteInputStream() })

        repeat(2) { client.execute(HttpRequest("PUT", server.uri("/upload"), Headers.EMPTY, body)).close() }

        server.requests shouldHaveSize 2
        received.get().size shouldBe 5L
    }

    @Test
    fun `closing the response aborts the exchange`() {
        val aborted = endlessBody()

        val response = client.execute(HttpRequest("GET", server.uri("/endless")))
        response.body.readNBytes(1024 * 1024)
        response.close()

        withClue("server saw the connection close") { aborted.await(20, TimeUnit.SECONDS).shouldBeTrue() }
    }

    @Test
    fun `interrupt while reading the body aborts the exchange with InterruptedException`() {
        val aborted = endlessBody()
        val failure = AtomicReference<Throwable>()
        val reading = CountDownLatch(1)

        val thread = Thread.ofPlatform().start {
            try {
                client.execute(HttpRequest("GET", server.uri("/endless"))).use { response ->
                    response.body.readNBytes(64 * 1024)
                    reading.countDown()
                    val buffer = ByteArray(8192)
                    while (response.body.read(buffer) >= 0) Thread.onSpinWait()
                }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        reading.await(20, TimeUnit.SECONDS).shouldBeTrue()
        thread.interrupt()
        thread.join(20_000)

        thread.isAlive.shouldBeFalse()
        failure.get().shouldBeInstanceOf<InterruptedException>()
        withClue("server saw the connection close") { aborted.await(20, TimeUnit.SECONDS).shouldBeTrue() }
    }

    @Test
    fun `interrupt while waiting for the response aborts the exchange with InterruptedException`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        server.handler = { exchange ->
            arrived.countDown()
            release.await(20, TimeUnit.SECONDS)
            writeUntilClosed(exchange, aborted)
        }
        val failure = AtomicReference<Throwable>()

        val thread = Thread.ofVirtual().start {
            try {
                client.execute(HttpRequest("GET", server.uri("/slow"))).close()
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        arrived.await(20, TimeUnit.SECONDS).shouldBeTrue()
        thread.interrupt()
        thread.join(20_000)
        release.countDown()

        thread.isAlive.shouldBeFalse()
        failure.get().shouldBeInstanceOf<InterruptedException>()
        withClue("server saw the connection close") { aborted.await(20, TimeUnit.SECONDS).shouldBeTrue() }
    }

    @Test
    fun `interrupt while sending an endless request body aborts the exchange with InterruptedException`() {
        val received = AtomicLong()
        val aborted = CountDownLatch(1)
        server.handler = { exchange ->
            if (exchange.requestMethod == "GET") {
                exchange.respond(200, "warm")
            } else {
                try {
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = exchange.requestBody.read(buffer)
                        if (read < 0) break
                        received.addAndGet(read.toLong())
                    }
                } finally {
                    aborted.countDown()
                }
            }
        }
        val failure = AtomicReference<Throwable>()
        // Always readable at once: on a reused connection the JDK client may pull such a body on the calling thread
        // before it waits for the response, where JdkHttpTransport must notice the interrupt itself. Whether the JDK
        // does so depends on timing, so this checks the contract but does not reliably reproduce a regression of that
        // check; the interrupt tests of TransferTest (push, copy) exercise it too.
        val endless = RequestBody.Stream(1L shl 40, {
            object : InputStream() {
                override fun read(): Int = 0

                override fun read(b: ByteArray, off: Int, len: Int): Int = len
            }
        })
        val thread = Thread.ofVirtual().start {
            try {
                client.execute(HttpRequest("GET", server.uri("/warm"))).use { it.body.readAllBytes() }
                client.execute(HttpRequest("PUT", server.uri("/upload"), body = endless)).close()
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        // interrupt in the middle of the transfer, from another thread
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (received.get() < 1024 * 1024 && System.nanoTime() < deadline) Thread.sleep(10)
        withClue("bytes the server received") { received.get() shouldBeGreaterThanOrEqualTo 1024L * 1024 }

        thread.interrupt()

        withClue("the exchange stopped") { thread.join(Duration.ofSeconds(10)).shouldBeTrue() }
        failure.get().shouldBeInstanceOf<InterruptedException>()
        withClue("server saw the connection close") { aborted.await(20, TimeUnit.SECONDS).shouldBeTrue() }
    }

    @Test
    fun `connection failures are IOExceptions`() {
        val port = TestServer.http().use { it.port } // closed again: nothing listens there

        shouldThrow<IOException> { client.execute(HttpRequest("GET", URI("http://127.0.0.1:$port/v2/"))) }
    }

    @Test
    fun `TLS with a trust store holding a self-signed certificate`() {
        val tls = TestServer.https(TestServer.keyStore("server.p12")).closeLater()
        tls.handler = { it.respond(200, "secure") }

        transport(TestServer.trustStore("server.p12")).closeLater()
            .execute(HttpRequest("GET", tls.uri("/v2/"))).use { response ->
                response.body.readAllBytes().decodeToString() shouldBe "secure"
            }
    }

    @Test
    fun `TLS rejects untrusted certificates and wrong host names`() {
        val tls = TestServer.https(TestServer.keyStore("server.p12")).closeLater()
        val wrongHost = TestServer.https(TestServer.keyStore("wrong-host.p12")).closeLater()

        shouldThrow<IOException> { client.execute(HttpRequest("GET", tls.uri("/v2/"))) }
        shouldThrow<IOException> {
            transport(TestServer.trustStore("wrong-host.p12")).closeLater().execute(HttpRequest("GET", wrongHost.uri("/v2/")))
        }
    }

    @Test
    fun `insecure TLS accepts untrusted certificates and wrong host names`() {
        val wrongHost = TestServer.https(TestServer.keyStore("wrong-host.p12")).closeLater()
        wrongHost.handler = { it.respond(200, "whatever") }

        insecureTransport().closeLater().execute(HttpRequest("GET", wrongHost.uri("/v2/"))).use { response ->
            response.status shouldBe 200
        }
    }

    /** The [size] and [crc] of a request body the server received. */
    private data class ReceivedBody(val size: Long, val crc: Long)

    /** Answers every request with `<bytes received>` and records size and CRC of the request body. */
    private fun receiveUploads(): AtomicReference<ReceivedBody> {
        val received = AtomicReference<ReceivedBody>()
        server.handler = { exchange ->
            val crc = CRC32()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            exchange.requestBody.use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    crc.update(buffer, 0, n)
                    total += n
                }
            }
            received.set(ReceivedBody(total, crc.value))
            exchange.respond(202)
        }
        return received
    }

    /** Serves an endless body; the latch opens once a write fails because the client went away. */
    private fun endlessBody(): CountDownLatch {
        val aborted = CountDownLatch(1)
        server.handler = { exchange ->
            exchange.sendResponseHeaders(200, 0)
            writeUntilClosed(exchange, aborted)
        }
        return aborted
    }

    private fun writeUntilClosed(exchange: HttpExchange, aborted: CountDownLatch) {
        val chunk = ByteArray(64 * 1024)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        try {
            if (exchange.responseCode < 0) exchange.sendResponseHeaders(200, 0)
            while (System.nanoTime() < deadline) {
                exchange.responseBody.write(chunk)
                exchange.responseBody.flush()
            }
        } catch (_: IOException) {
            aborted.countDown()
        }
    }
}

/** Deterministic pseudo-random data of [size] bytes, generated one 64 KiB chunk at a time. */
class Generated(private val size: Long, private val seed: Long = 42) {
    fun forEachChunk(action: (ByteArray, Int) -> Unit) {
        val random = SplittableRandom(seed)
        val chunk = ByteArray(64 * 1024)
        var remaining = size
        while (remaining > 0) {
            random.nextBytes(chunk)
            val length = minOf(remaining, chunk.size.toLong()).toInt()
            action(chunk, length)
            remaining -= length
        }
    }

    fun crc(): Long = CRC32().also { crc -> forEachChunk { chunk, length -> crc.update(chunk, 0, length) } }.value

    fun inputStream(): InputStream = object : InputStream() {
        private val random = SplittableRandom(seed)
        private val chunk = ByteArray(64 * 1024)
        private var position = chunk.size
        private var remaining = size

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining == 0L) return -1
            if (position == chunk.size) {
                random.nextBytes(chunk)
                position = 0
            }
            val n = minOf(len.toLong(), (chunk.size - position).toLong(), remaining).toInt()
            System.arraycopy(chunk, position, b, off, n)
            position += n
            remaining -= n
            return n
        }
    }
}
