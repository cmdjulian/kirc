package de.cmdjulian.kirc.cli.supplychain.osv

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A fake OSV API on a local port, answering with recorded (trimmed) responses. */
internal class FakeOsv : AutoCloseable {
    /** The records `GET /v1/vulns/<id>` returns, by id. */
    val vulns = ConcurrentHashMap<String, String>()

    /** How often each record was fetched. */
    val vulnFetches = ConcurrentHashMap<String, AtomicInteger>()

    /** The bodies of the `POST /v1/querybatch` and `POST /v1/query` requests, in order. */
    val batchRequests: MutableList<JsonObject> = Collections.synchronizedList(ArrayList())
    val queryRequests: MutableList<JsonObject> = Collections.synchronizedList(ArrayList())

    /** Answers a `querybatch` body; by default no vulnerabilities for every query. */
    @Volatile
    var batch: (JsonObject) -> String = { body -> """{"results":[${List(body.queries().size) { "{}" }.joinToString(",")}]}""" }

    /** Answers a `query` body. */
    @Volatile
    var query: (JsonObject) -> String = { "{}" }

    /** Statuses to answer with before the real response, one per request (e.g. 429 for rate limiting; 0 drops the connection). */
    val failures: MutableList<Int> = Collections.synchronizedList(ArrayList())

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange -> exchange.use { handle(it) } }
        start()
    }

    val baseUrl: URI get() = URI.create("http://127.0.0.1:${server.address.port}")

    private fun handle(exchange: HttpExchange) {
        val failure = synchronized(failures) { failures.removeFirstOrNull() }
        if (failure == 0) {
            // no response at all: the client reads the end of the stream
            exchange.close()
            return
        }
        if (failure != null) {
            exchange.responseHeaders.add("Retry-After", "2")
            respond(exchange, failure, """{"code":8,"message":"Resource exhausted"}""")
            return
        }
        val path = exchange.requestURI.rawPath
        when {
            exchange.requestMethod == "GET" && path.startsWith("/v1/vulns/") -> {
                val id = URLDecoder.decode(path.removePrefix("/v1/vulns/"), Charsets.UTF_8)
                vulnFetches.getOrPut(id) { AtomicInteger() }.incrementAndGet()
                val record = vulns[id]
                if (record == null) respond(exchange, 404, """{"code":5,"message":"Bug not found."}""") else respond(exchange, 200, record)
            }

            exchange.requestMethod == "POST" && path == "/v1/querybatch" -> {
                val body = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
                batchRequests += body
                respond(exchange, 200, batch(body))
            }

            exchange.requestMethod == "POST" && path == "/v1/query" -> {
                val body = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
                queryRequests += body
                respond(exchange, 200, query(body))
            }

            else -> respond(exchange, 500, "unexpected request ${exchange.requestMethod} $path")
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    override fun close() = server.stop(0)

    companion object {
        /** A recorded response of the test resources. */
        fun resource(name: String): String = checkNotNull(FakeOsv::class.java.getResourceAsStream("/supplychain/osv/$name")) {
            "missing fixture $name"
        }.use { it.readAllBytes().decodeToString() }
    }
}

/** The queries of a `querybatch` body. */
internal fun JsonObject.queries(): List<JsonObject> = getValue("queries").jsonArray.map { it.jsonObject }
