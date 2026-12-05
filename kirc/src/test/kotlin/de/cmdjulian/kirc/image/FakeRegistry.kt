package de.cmdjulian.kirc.image

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.transport.respond
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * An in-memory registry on a [TestServer] that implements enough of the distribution API for the high-level
 * operations: manifests, blobs with `Range`, upload sessions, cross-repository mounts and (optionally) the referrers
 * API. Hooks let tests delay or break blob downloads and uploads.
 */
class FakeRegistry : AutoCloseable {
    /** An upload session of [repository]: what was uploaded so far. */
    private class Upload(val repository: String, val content: ByteArrayOutputStream)

    val server: TestServer = TestServer.http()
    val registry: Registry = Registry(server.authority)

    private val manifests = ConcurrentHashMap<String, ConcurrentHashMap<String, StoredManifest>>()
    private val blobs = ConcurrentHashMap<String, ConcurrentHashMap<Digest, ByteArray>>()
    private val uploads = ConcurrentHashMap<String, Upload>()

    /** Upload session ids that were cancelled with `DELETE`. */
    val cancelledUploads: MutableList<String> = CopyOnWriteArrayList()

    /** Whether the registry offers the referrers API (and answers `OCI-Subject`). */
    @Volatile
    var referrersApi: Boolean = false

    /** Repositories that refuse cross-repository mounts into them with 403 (credentials without pull on the source). */
    val mountDenied: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether manifest responses carry `Docker-Content-Digest`. */
    @Volatile
    var sendDigest: Boolean = true

    /** Called for every blob `GET` before it is served; returns `true` if it answered the exchange itself. */
    @Volatile
    var blobGet: (repository: String, digest: Digest, exchange: HttpExchange) -> Boolean = { _, _, _ -> false }

    /** Called for every upload `PATCH` and `PUT` (session id) before it is handled; returns `true` if it answered. */
    @Volatile
    var upload: (id: String, exchange: HttpExchange) -> Boolean = { _, _ -> false }

    /** Blob `GET`s in flight and the most seen at once. */
    val blobGetsInFlight = AtomicInteger()
    val maxBlobGetsInFlight = AtomicInteger()

    init {
        server.handler = ::handle
    }

    fun repository(path: String): RepositoryRef = RepositoryRef(registry, Repository(path))

    fun reference(path: String): ImageReference = ImageReference.parse("${registry.value}/$path")

    /** A client talking to this registry (and, with [others], to them). */
    fun client(vararg others: FakeRegistry, configure: RegistryClient.Builder.() -> Unit = {}): RegistryClient {
        val hosts = RegistryHosts.builder()
        (listOf(this) + others).forEach { hosts.endpoint(it.registry, it.server.base) }
        return RegistryClient.builder().registryHosts(hosts.build()).maxAttempts(1).apply(configure).build()
    }

    /** Stores [image] in [repository]: blobs, manifests by digest and the root by [tag]. */
    fun put(repository: String, image: TestImage, tag: String? = "latest") {
        image.blobs.forEach { [digest, bytes] -> blobs(repository)[digest] = bytes }
        image.manifests.forEach { [digest, manifest] -> manifests(repository)[digest.toString()] = manifest }
        if (tag != null) manifests(repository)[tag] = image.manifests.getValue(image.digest)
    }

    fun manifest(repository: String, reference: String): StoredManifest? = manifests[repository]?.get(reference)

    fun blob(repository: String, digest: Digest): ByteArray? = blobs[repository]?.get(digest)

    fun blobs(repository: String): ConcurrentHashMap<Digest, ByteArray> = blobs.computeIfAbsent(repository) { ConcurrentHashMap() }

    fun manifests(repository: String): ConcurrentHashMap<String, StoredManifest> =
        manifests.computeIfAbsent(repository) { ConcurrentHashMap() }

    private fun handle(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath
        val method = exchange.requestMethod
        if (path == "/v2/" || path == "/v2") return exchange.respond(200)
        val query = query(exchange)
        for (kind in listOf("/manifests/", "/blobs/uploads", "/blobs/", "/referrers/", "/tags/list")) {
            val at = path.indexOf(kind)
            if (at < 0) continue
            val repository = path.substring(4, at)
            val rest = path.substring(at + kind.length).removePrefix("/")
            return when (kind) {
                "/manifests/" -> manifest(exchange, method, repository, rest)

                "/blobs/uploads" -> upload(exchange, method, repository, rest, query)

                "/blobs/" -> blob(exchange, method, repository, Digest.parse(rest))

                "/referrers/" -> referrers(exchange, repository, Digest.parse(rest))

                else -> exchange.json(
                    200,
                    """{"name":"$repository","tags":[${manifests(repository).keys.filter { ':' !in it }.joinToString { "\"$it\"" }}]}""",
                )
            }
        }
        exchange.json(404, """{"errors":[{"code":"NAME_UNKNOWN","message":"no route $method $path"}]}""")
    }

    private fun manifest(exchange: HttpExchange, method: String, repository: String, reference: String) {
        when (method) {
            "GET", "HEAD" -> {
                (val mediaType, val bytes) = manifests[repository]?.get(reference)
                    ?: return exchange.json(404, """{"errors":[{"code":"MANIFEST_UNKNOWN","message":"$reference"}]}""")
                val headers =
                    listOfNotNull(
                        "Content-Type" to mediaType,
                        ("Docker-Content-Digest" to Digest.of(bytes).toString()).takeIf { sendDigest },
                    )
                if (method == "HEAD") head(exchange, bytes.size, headers) else exchange.respond(200, bytes, *headers.toTypedArray())
            }

            "PUT" -> {
                val bytes = exchange.requestBody.readAllBytes()
                val mediaType = exchange.requestHeaders.getFirst("Content-Type")
                val digest = Digest.of(bytes)
                val stored = StoredManifest(mediaType, bytes)
                manifests(repository)[digest.toString()] = stored
                if (!reference.startsWith("sha256:")) manifests(repository)[reference] = stored
                val subject = Manifest.parse(bytes, mediaType).subject
                val headers = listOfNotNull(
                    "Docker-Content-Digest" to digest.toString(),
                    "Location" to "/v2/$repository/manifests/$digest",
                    subject?.takeIf { referrersApi }?.let { "OCI-Subject" to it.digest.toString() },
                )
                exchange.respond(201, "", *headers.toTypedArray())
            }

            else -> exchange.respond(405)
        }
    }

    private fun blob(exchange: HttpExchange, method: String, repository: String, digest: Digest) {
        val bytes =
            blobs[repository]?.get(digest) ?: return exchange.json(404, """{"errors":[{"code":"BLOB_UNKNOWN","message":"$digest"}]}""")
        if (method ==
            "HEAD"
        ) {
            return head(
                exchange,
                bytes.size,
                listOf("Content-Type" to "application/octet-stream", "Docker-Content-Digest" to digest.toString()),
            )
        }
        val inFlight = blobGetsInFlight.incrementAndGet()
        maxBlobGetsInFlight.accumulateAndGet(inFlight, ::maxOf)
        var decremented = false
        try {
            if (blobGet(repository, digest, exchange)) return
            // Decrement before sending the response so the client cannot finish and launch the next
            // transfer before this handler exits, which would otherwise overcount in-flight gets.
            blobGetsInFlight.decrementAndGet()
            decremented = true
            val range = exchange.requestHeaders.getFirst("Range")?.removePrefix("bytes=")
            if (range != null) {
                val start = range.substringBefore('-').toInt()
                val end = range.substringAfter('-').ifEmpty { null }?.toInt() ?: (bytes.size - 1)
                exchange.respond(206, bytes.copyOfRange(start, end + 1), "Content-Range" to "bytes $start-$end/${bytes.size}")
            } else {
                exchange.respond(200, bytes, "Content-Type" to "application/octet-stream", "Docker-Content-Digest" to digest.toString())
            }
        } finally {
            if (!decremented) blobGetsInFlight.decrementAndGet()
        }
    }

    private fun upload(exchange: HttpExchange, method: String, repository: String, id: String, query: Map<String, String>) {
        if (method == "POST") {
            val mount = query["mount"]?.let { Digest.parse(it) }
            val from = query["from"]
            if (mount != null && from != null && repository in mountDenied) {
                return exchange.json(403, """{"errors":[{"code":"DENIED","message":"no pull access to $from"}]}""")
            }
            if (mount != null && from != null) {
                blobs[from]?.get(mount)?.let {
                    blobs(repository)[mount] = it
                    return exchange.respond(
                        201,
                        "",
                        "Location" to "/v2/$repository/blobs/$mount",
                        "Docker-Content-Digest" to mount.toString(),
                    )
                }
            }
            val session = UUID.randomUUID().toString()
            uploads[session] = Upload(repository, ByteArrayOutputStream())
            return exchange.respond(202, "", "Location" to "/v2/$repository/blobs/uploads/$session", "Range" to "0-0")
        }
        if (upload(id, exchange)) return
        val content = uploads[id]?.content ?: return exchange.json(404, """{"errors":[{"code":"BLOB_UPLOAD_UNKNOWN","message":"$id"}]}""")
        when (method) {
            "PATCH" -> {
                val size = synchronized(content) {
                    content.write(exchange.requestBody.readAllBytes())
                    content.size()
                }
                exchange.respond(202, "", "Location" to "/v2/$repository/blobs/uploads/$id", "Range" to "0-${size - 1}")
            }

            "PUT" -> {
                val bytes = synchronized(content) {
                    content.write(exchange.requestBody.readAllBytes())
                    content.toByteArray()
                }
                val digest = Digest.parse(query.getValue("digest"))
                if (Digest.of(bytes, digest.algorithm) != digest) {
                    return exchange.json(400, """{"errors":[{"code":"DIGEST_INVALID","message":"$digest"}]}""")
                }
                uploads.remove(id)
                blobs(repository)[digest] = bytes
                exchange.respond(201, "", "Location" to "/v2/$repository/blobs/$digest", "Docker-Content-Digest" to digest.toString())
            }

            "DELETE" -> {
                uploads.remove(id)
                cancelledUploads += id
                exchange.respond(204)
            }

            else -> exchange.respond(405)
        }
    }

    private fun referrers(exchange: HttpExchange, repository: String, subject: Digest) {
        if (!referrersApi) return exchange.json(404, """{"errors":[{"code":"UNSUPPORTED","message":"no referrers API"}]}""")
        val stored = manifests(repository).filterKeys { it.startsWith("sha256:") }.values.distinctBy { Digest.of(it.bytes) }
        val referrers =
            stored.mapNotNull { (val mediaType, val bytes) ->
                val manifest = Manifest.parse(bytes, mediaType)
                if (manifest.subject?.digest != subject) return@mapNotNull null
                val artifactType = manifest.artifactType ?: (manifest as? ImageManifest)?.config?.mediaType
                Descriptor(
                    mediaType,
                    Digest.of(bytes),
                    bytes.size.toLong(),
                    annotations = manifest.annotations,
                    artifactType = artifactType,
                )
            }
        exchange.respond(200, ImageIndex(MediaTypes.OCI_INDEX, referrers).encode(), "Content-Type" to MediaTypes.OCI_INDEX)
    }

    private fun head(exchange: HttpExchange, size: Int, headers: List<Pair<String, String>>) {
        headers.forEach { [name, value] -> exchange.responseHeaders.add(name, value) }
        exchange.responseHeaders.add("Content-Length", size.toString())
        exchange.sendResponseHeaders(200, -1)
    }

    private fun query(exchange: HttpExchange): Map<String, String> =
        exchange.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }
            .associate {
                URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
            }

    override fun close() = server.close()
}
