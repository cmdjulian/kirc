package de.cmdjulian.kirc.cli.supplychain.nvd

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** A fake NVD CVE API 2.0 on a local port, answering with recorded (trimmed) responses. */
internal class FakeNvd : AutoCloseable {
    /** The pages `?virtualMatchString=<product>` returns, by product (e.g. `cpe:2.3:a:oracle:jdk`); empty for others. */
    val products = ConcurrentHashMap<String, String>()

    /** The answers of `?cveId=<id>`, by id; empty for others. */
    val cves = ConcurrentHashMap<String, String>()

    /** The query parameters of every request, in order. */
    val requests: MutableList<Map<String, String>> = Collections.synchronizedList(ArrayList())

    /** The `apiKey` header of every request, in order (null without one). */
    val apiKeys: MutableList<String?> = Collections.synchronizedList(ArrayList())

    /** Statuses to answer with before the real response, one per request (e.g. 403 for rate limiting). */
    val failures: MutableList<Int> = Collections.synchronizedList(ArrayList())

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange -> exchange.use { handle(it) } }
        start()
    }

    /** The CVE API endpoint of the fake. */
    val baseUrl: URI get() = URI.create("http://127.0.0.1:${server.address.port}/rest/json/cves/2.0")

    private fun handle(exchange: HttpExchange) {
        val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
            URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
        }
        requests += query
        apiKeys += exchange.requestHeaders.getFirst("apiKey")
        val failure = synchronized(failures) { failures.removeFirstOrNull() }
        if (failure == 0) {
            // no response at all: the client reads the end of the stream
            exchange.close()
            return
        }
        if (failure != null) {
            respond(exchange, failure, "")
            return
        }
        if (exchange.requestMethod != "GET" || exchange.requestURI.rawPath != "/rest/json/cves/2.0") {
            respond(exchange, 404, "")
            return
        }
        val body = query["virtualMatchString"]?.let { products[it] } ?: query["cveId"]?.let { cves[it] } ?: EMPTY
        respond(exchange, 200, body)
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
    }

    override fun close() = server.stop(0)

    companion object {
        /** An answer without CVEs. */
        const val EMPTY = """{"resultsPerPage":0,"startIndex":0,"totalResults":0,"vulnerabilities":[]}"""

        /** A recorded response of the test resources. */
        fun resource(name: String): String = checkNotNull(FakeNvd::class.java.getResourceAsStream("/supplychain/nvd/$name")) {
            "missing fixture $name"
        }.use { it.readAllBytes().decodeToString() }

        /** A fake answering for the Temurin 21.0.5 JDK of the test images: two CVEs affect it. */
        fun forTestJdk(): FakeNvd = FakeNvd().apply {
            products["cpe:2.3:a:oracle:jdk"] = resource("cves-oracle-jdk.json")
            products["cpe:2.3:a:oracle:openjdk"] = resource("cves-oracle-openjdk.json")
            cves["CVE-2025-21502"] = resource("cve-CVE-2025-21502.json")
        }
    }
}
