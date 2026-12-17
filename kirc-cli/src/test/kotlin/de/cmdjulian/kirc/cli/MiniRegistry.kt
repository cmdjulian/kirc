package de.cmdjulian.kirc.cli

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tiny in-memory plain-HTTP registry on [host]: manifests, blobs and chunked uploads, enough for `kirc mutate`,
 * `kirc index create`, `kirc tag` and `kirc copy`. With [basicAuth] (`user:password`) every request needs that Basic
 * authorization, else it is challenged with 401. [authorizations] records every `Authorization` header received.
 *
 * Like a real plain-HTTP registry it answers a TLS client hello at once with `400 Bad Request` (the JDK `HttpServer`
 * would wait for a request line until the client's connect timeout), so a client trying `https` first fails fast.
 */
internal class MiniRegistry(private val host: InetAddress = InetAddress.getLoopbackAddress(), private val basicAuth: String? = null) :
    AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val front = ServerSocket(0, 0, host)
    private val manifests = ConcurrentHashMap<String, Pair<String, ByteArray>>()
    private val blobs = ConcurrentHashMap<String, ByteArray>()
    private val uploads = ConcurrentHashMap<String, ByteArrayOutputStream>()
    private val blobGets = AtomicInteger()

    /** How many blob downloads (GET) the registry served. */
    val blobReads: Int get() = blobGets.get()

    /** Every `Authorization` header received, in order. */
    val authorizations: MutableList<String> = CopyOnWriteArrayList()

    val authority: String get() = "${host.hostAddress}:${front.localPort}"

    init {
        server.createContext("/") { exchange -> exchange.use { handle(it) } }
        server.executor = executor
        server.start()
        Thread.ofVirtual().name("mini-registry-accept").start {
            while (true) {
                val client = ignoringIoErrors(null) { front.accept() } ?: break
                Thread.ofVirtual().start { forward(client) }
            }
        }
    }

    /** Rejects a TLS client hello like a plain-HTTP server and relays everything else to [server]. */
    private fun forward(client: Socket) = client.use {
        val input = PushbackInputStream(client.getInputStream(), 1)
        val first = ignoringIoErrors(-1) { input.read() }
        if (first == -1) return@use
        if (first == TLS_HANDSHAKE) {
            ignoringIoErrors(Unit) {
                client.getOutputStream().write("HTTP/1.0 400 Bad Request\r\nConnection: close\r\n\r\n".encodeToByteArray())
            }
            return@use
        }
        input.unread(first)
        Socket(InetAddress.getLoopbackAddress(), server.address.port).use { backend ->
            Thread.ofVirtual().start {
                ignoringIoErrors(Unit) {
                    input.transferTo(backend.getOutputStream())
                    backend.shutdownOutput()
                }
            }
            ignoringIoErrors(Unit) { backend.getInputStream().transferTo(client.getOutputStream()) }
        }
    }

    // a closed connection ends the relay; the client sees the closed socket
    @Suppress("SwallowedException")
    private inline fun <T> ignoringIoErrors(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        fallback
    }

    fun manifest(repository: String, reference: String): Pair<String, ByteArray>? = manifests["$repository/$reference"]

    fun blob(repository: String, digest: Digest): ByteArray? = blobs["$repository/$digest"]

    /** Stores blob [bytes] in [repository] and returns its descriptor of [mediaType] with [annotations]. */
    fun putBlob(repository: String, mediaType: String, bytes: ByteArray, annotations: Map<String, String> = emptyMap()): Descriptor {
        blobs["$repository/${Digest.of(bytes)}"] = bytes
        return Descriptor(mediaType, Digest.of(bytes), bytes.size.toLong(), annotations = annotations)
    }

    fun putManifest(repository: String, reference: String, mediaType: String, bytes: ByteArray) {
        manifests["$repository/${Digest.of(bytes)}"] = mediaType to bytes
        manifests["$repository/$reference"] = mediaType to bytes
    }

    /** Stores an image of [platform] in [repository] and returns its index descriptor. */
    fun image(platform: Platform, repository: String = "app", content: String = ""): Descriptor {
        val layer = "layer-${platform.architecture}$content".encodeToByteArray()
        blobs["$repository/${Digest.of(layer)}"] = layer
        val config = ImageConfig(architecture = platform.architecture, os = platform.os, config = ContainerConfig()).encode()
        blobs["$repository/${Digest.of(config)}"] = config
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
            listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(layer), layer.size.toLong())),
        ).encode()
        manifests["$repository/${Digest.of(manifest)}"] = MediaTypes.OCI_MANIFEST to manifest
        return Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifest), manifest.size.toLong(), platform = platform)
    }

    /** Stores an image of [platform] in [repository] under [tag]. */
    fun tagImage(repository: String, tag: String, platform: Platform) {
        val descriptor = image(platform, repository)
        val (mediaType, bytes) = manifest(repository, descriptor.digest.toString())!!
        putManifest(repository, tag, mediaType, bytes)
    }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath
        val method = exchange.requestMethod
        exchange.requestHeaders.getFirst("Authorization")?.let(authorizations::add)
        if (basicAuth != null && exchange.requestHeaders.getFirst("Authorization") != basic(basicAuth)) {
            return exchange.send(401, headers = mapOf("WWW-Authenticate" to "Basic realm=\"mini\""))
        }
        if (path == "/v2/" || path == "/v2") return exchange.send(200)
        val query = exchange.requestURI.rawQuery.orEmpty().split('&').filter { '=' in it }
            .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        when {
            path == "/v2/_catalog" -> {
                val repositories = manifests.keys.map { it.substringBeforeLast('/') }.distinct().sorted()
                val body = repositories.joinToString(",", """{"repositories":[""", "]}") { "\"$it\"" }
                exchange.send(200, body.encodeToByteArray(), mapOf("Content-Type" to "application/json"))
            }

            path.endsWith("/tags/list") -> {
                val repository = path.substring(4, path.length - "/tags/list".length)
                val tags = manifests.keys.filter { it.substringBeforeLast('/') == repository }
                    .map { it.substringAfterLast('/') }
                    .filterNot { it.startsWith("sha256:") }
                    .sorted()
                if (tags.isEmpty()) return exchange.send(404)
                val body = tags.joinToString(",", """{"name":"$repository","tags":[""", "]}") { "\"$it\"" }
                exchange.send(200, body.encodeToByteArray(), mapOf("Content-Type" to "application/json"))
            }

            "/manifests/" in path -> {
                val repository = path.substring(4, path.indexOf("/manifests/"))
                val reference = path.substringAfter("/manifests/")
                if (method == "PUT") {
                    val bytes = exchange.requestBody.readAllBytes()
                    putManifest(repository, reference, exchange.requestHeaders.getFirst("Content-Type"), bytes)
                    return exchange.send(201, headers = mapOf("Docker-Content-Digest" to Digest.of(bytes).toString()))
                }
                if (method == "DELETE") {
                    val (_, bytes) = manifest(repository, reference) ?: return exchange.send(404)
                    // a tag goes alone (OCI distribution 1.1), a digest takes every tag pointing to it along
                    if (!reference.startsWith("sha256:")) {
                        manifests.remove("$repository/$reference")
                        return exchange.send(202)
                    }
                    val digest = Digest.of(bytes)
                    manifests.entries.removeIf { (key, value) -> key.startsWith("$repository/") && Digest.of(value.second) == digest }
                    return exchange.send(202)
                }
                val (mediaType, bytes) = manifest(repository, reference) ?: return exchange.send(404)
                val headers = mapOf("Content-Type" to mediaType, "Docker-Content-Digest" to Digest.of(bytes).toString())
                exchange.send(200, bytes.takeIf { method != "HEAD" }, headers, bytes.size)
            }

            "/blobs/uploads" in path -> {
                val repository = path.substring(4, path.indexOf("/blobs/uploads"))
                val id = path.substringAfter("/blobs/uploads").removePrefix("/")
                if (method == "POST") {
                    val session = UUID.randomUUID().toString()
                    uploads[session] = ByteArrayOutputStream()
                    return exchange.send(202, headers = mapOf("Location" to "/v2/$repository/blobs/uploads/$session", "Range" to "0-0"))
                }
                val content = uploads[id] ?: return exchange.send(404)
                content.write(exchange.requestBody.readAllBytes())
                if (method == "PATCH") {
                    return exchange.send(
                        202,
                        headers = mapOf("Location" to "/v2/$repository/blobs/uploads/$id", "Range" to "0-${content.size() - 1}"),
                    )
                }
                val digest = query.getValue("digest")
                blobs["$repository/$digest"] = content.toByteArray()
                exchange.send(201, headers = mapOf("Location" to "/v2/$repository/blobs/$digest", "Docker-Content-Digest" to digest))
            }

            "/blobs/" in path -> {
                if (method == "GET") blobGets.incrementAndGet()
                val repository = path.substring(4, path.indexOf("/blobs/"))
                val bytes = blobs["$repository/${path.substringAfter("/blobs/")}"] ?: return exchange.send(404)
                exchange.send(200, bytes.takeIf { method != "HEAD" }, mapOf("Content-Type" to "application/octet-stream"), bytes.size)
            }

            else -> exchange.send(404)
        }
    }

    private fun HttpExchange.send(status: Int, body: ByteArray? = null, headers: Map<String, String> = emptyMap(), length: Int = 0) {
        headers.forEach { (name, value) -> responseHeaders.add(name, value) }
        if (body != null) {
            sendResponseHeaders(status, body.size.toLong())
            responseBody.write(body)
        } else {
            if (length > 0) responseHeaders.add("Content-Length", length.toString())
            sendResponseHeaders(status, -1)
        }
    }

    override fun close() {
        front.close()
        server.stop(0)
        executor.close()
    }

    companion object {
        private const val TLS_HANDSHAKE = 0x16

        /** The `Authorization` header value of Basic [userAndPassword] (`user:password`). */
        fun basic(userAndPassword: String): String = "Basic " + Base64.getEncoder().encodeToString(userAndPassword.encodeToByteArray())
    }
}
