package de.cmdjulian.kirc.transport

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** A request as the [TestServer] saw it. */
class Recorded(val method: String, val uri: URI, val headers: Headers, val protocol: String) {
    val path: String get() = uri.rawPath
    val query: Map<String, List<String>>
        get() = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.groupBy(
            { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) },
            { URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8) },
        )

    override fun toString(): String = "$method $uri"
}

/**
 * A small HTTP(S) server on `com.sun.net.httpserver` for transport and protocol tests. Every request is recorded
 * (without its body) and handed to [handler] on a daemon platform thread of a cached pool.
 *
 * Not on virtual threads: the JDK `HttpServer` serializes its exchanges on monitors (`synchronized`), and with many
 * concurrent requests (the facades' 100 concurrent resolves) handlers contending on them pinned all carrier threads in
 * native images (GraalVM for JDK 21), so the client's virtual threads, kirc's, could no longer run. The server is the
 * test's infrastructure; kirc's own threads stay virtual.
 */
class TestServer private constructor(private val server: HttpServer, val scheme: String) : AutoCloseable {
    private val executor: ExecutorService =
        Executors.newCachedThreadPool(Thread.ofPlatform().name("test-server-", 0).daemon(true).factory())
    val requests: MutableList<Recorded> = CopyOnWriteArrayList()

    @Volatile
    var handler: (HttpExchange) -> Unit = { it.respond(404) }

    init {
        server.executor = executor
        server.createContext("/") { exchange ->
            try {
                val headers = Headers.builder()
                exchange.requestHeaders.forEach { [name, values] -> values.forEach { headers.add(name, it) } }
                requests += Recorded(exchange.requestMethod, exchange.requestURI, headers.build(), exchange.protocol)
                handler(exchange)
            } catch (_: IOException) {
                // client went away
            } catch (_: InterruptedException) {
                // server stopped while the handler waited
            } catch (e: Throwable) {
                System.err.println("TestServer handler failed: ${e.stackTraceToString()}")
                try {
                    exchange.respond(599, e.toString())
                } catch (_: IOException) {
                }
            } finally {
                exchange.close()
            }
        }
        server.start()
    }

    val port: Int get() = server.address.port

    /** The base URI, `http(s)://127.0.0.1:port`. */
    val base: URI get() = URI("$scheme://127.0.0.1:$port")

    /** The registry name of this server, `127.0.0.1:port`. */
    val authority: String get() = "127.0.0.1:$port"

    fun uri(pathAndQuery: String): URI = URI("$base$pathAndQuery")

    fun requests(path: String): List<Recorded> = requests.filter { it.path == path }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    companion object {
        fun http(): TestServer = TestServer(HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0), "http")

        fun https(keyStore: KeyStore): TestServer {
            val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(keyStore, PASSWORD) }.keyManagers
            val context = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
            val server = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.httpsConfigurator = HttpsConfigurator(context)
            return TestServer(server, "https")
        }

        val PASSWORD: CharArray = "changeit".toCharArray()

        fun keyStore(name: String): KeyStore = KeyStore.getInstance("PKCS12").apply {
            TestServer::class.java.getResourceAsStream("/tls/$name")!!.use { load(it, PASSWORD) }
        }

        /** A trust store holding only the certificate of the key store [name]. */
        fun trustStore(name: String): KeyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("server", keyStore(name).getCertificate("server"))
        }
    }
}

fun HttpExchange.respond(status: Int, body: String = "", vararg headers: Pair<String, String>) =
    respond(status, body.encodeToByteArray(), *headers)

fun HttpExchange.respond(status: Int, body: ByteArray, vararg headers: Pair<String, String>) {
    headers.forEach { [name, value] -> responseHeaders.add(name, value) }
    val noBody = requestMethod == "HEAD" || status == 204 || status == 304
    sendResponseHeaders(
        status,
        if (noBody) {
            -1
        } else if (body.isEmpty()) {
            -1
        } else {
            body.size.toLong()
        },
    )
    if (!noBody && body.isNotEmpty()) responseBody.use { it.write(body) }
}

fun HttpExchange.json(status: Int, body: String, vararg headers: Pair<String, String>) =
    respond(status, body, "Content-Type" to "application/json", *headers)
