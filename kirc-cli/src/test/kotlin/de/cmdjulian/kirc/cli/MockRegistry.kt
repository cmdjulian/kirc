package de.cmdjulian.kirc.cli

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream

/** An in-memory registry behind a plain-HTTP proxy port (TLS handshakes are refused so kirc falls back to http). */
internal class MockRegistry : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val proxy = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val manifests = ConcurrentHashMap<String, Pair<String, ByteArray>>()
    private val tagsByRepo = ConcurrentHashMap<String, MutableSet<String>>()
    private val blobs = ConcurrentHashMap<String, ByteArray>()
    private val uploads = ConcurrentHashMap<String, ByteArrayOutputStream>()

    /** The status a tag delete gets instead of deleting the tag (a registry that deletes by digest only), `null` to delete it. */
    @Volatile
    var tagDeleteStatus: Int? = null

    /** JSON answers by request path, served before the seeded content (status to body). */
    val rawJson = ConcurrentHashMap<String, Pair<Int, String>>()

    val authority: String get() = "127.0.0.1:${proxy.localPort}"

    init {
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/") { exchange -> exchange.use { handle(it) } }
        server.start()
        Thread.startVirtualThread {
            while (!proxy.isClosed) {
                val client = runCatching { proxy.accept() }.getOrNull() ?: break
                Thread.startVirtualThread { forwardPlainHttp(client) }
            }
        }
    }

    private fun forwardPlainHttp(client: Socket) {
        client.use { c ->
            val cin = c.getInputStream()
            val first = cin.read()
            // Reject TLS ClientHello (0x16) immediately so kirc falls back to http:// without a 30s timeout.
            if (first < 0 || first == 0x16) return
            Socket(InetAddress.getLoopbackAddress(), server.address.port).use { upstream ->
                val uout = upstream.getOutputStream()
                uout.write(first)
                uout.flush()
                val t1 =
                    Thread.startVirtualThread {
                        val _ = runCatching { cin.transferTo(uout) }
                        val _ = runCatching { upstream.shutdownOutput() }
                    }
                val _ = runCatching { upstream.getInputStream().transferTo(c.getOutputStream()) }
                val _ = runCatching { c.shutdownOutput() }
                t1.join(1000)
            }
        }
    }

    /** The media type and bytes of manifest [reference] (tag or digest) in [repo], or null. */
    fun manifest(repo: String, reference: String): Pair<String, ByteArray>? = manifests["$repo/$reference"]

    /** The bytes of blob [digest] in [repo], or null. */
    fun blob(repo: String, digest: Digest): ByteArray? = blobs["$repo/$digest"]

    /** How often each blob (by digest) was downloaded with a `GET`. */
    val blobDownloads: MutableMap<String, Int> = ConcurrentHashMap()

    /** Stores [bytes] as blob in [repo] and returns its digest. */
    fun putBlob(repo: String, bytes: ByteArray): Digest = Digest.of(bytes).also { blobs["$repo/$it"] = bytes }

    /** Stores manifest [bytes] in [repo] by digest, and under [tag] if given; returns its digest. */
    fun putManifest(repo: String, mediaType: String, bytes: ByteArray, tag: String? = null): Digest {
        val digest = Digest.of(bytes)
        manifests["$repo/$digest"] = mediaType to bytes
        if (tag != null) {
            manifests["$repo/$tag"] = mediaType to bytes
            tagsByRepo.getOrPut(repo) { ConcurrentHashMap.newKeySet() } += tag
        }
        return digest
    }

    /** Stores a one-layer image of [platform] as [repo]:[tag] and returns its manifest digest. */
    fun seedImage(repo: String, tag: String, platform: Platform): Digest {
        val layer = ByteArrayOutputStream().also { raw ->
            GZIPOutputStream(raw).use { it.write("layer-$tag".toByteArray()) }
        }.toByteArray()
        val layerDigest = Digest.of(layer)
        blobs["$repo/$layerDigest"] = layer

        val config = ImageConfig(architecture = platform.architecture, os = platform.os).encode()
        val configDigest = Digest.of(config)
        blobs["$repo/$configDigest"] = config

        val manifest = ImageManifest(
            schemaVersion = 2,
            mediaType = MediaTypes.OCI_MANIFEST,
            config = Descriptor(MediaTypes.OCI_CONFIG, configDigest, config.size.toLong()),
            layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, layerDigest, layer.size.toLong())),
        ).encode()
        val manifestDigest = Digest.of(manifest)
        manifests["$repo/$manifestDigest"] = MediaTypes.OCI_MANIFEST to manifest
        manifests["$repo/$tag"] = MediaTypes.OCI_MANIFEST to manifest
        tagsByRepo.getOrPut(repo) { ConcurrentHashMap.newKeySet() } += tag
        return manifestDigest
    }

    /**
     * Pushes one single-layer image per platform of [platforms] and an index of them as [repo]:[tag]; returns the index
     * digest and the manifest digest of each platform.
     */
    fun seedIndex(repo: String, tag: String, platforms: List<Platform>): Pair<Digest, Map<Platform, Digest>> {
        val descriptors = platforms.associateWith { platform ->
            val layer = ByteArrayOutputStream().also { raw ->
                GZIPOutputStream(raw).use { it.write("layer-$platform".encodeToByteArray()) }
            }.toByteArray()
            val config = ImageConfig(architecture = platform.architecture, os = platform.os, variant = platform.variant).encode()
            val manifest = ImageManifest(
                mediaType = MediaTypes.OCI_MANIFEST,
                config = Descriptor(MediaTypes.OCI_CONFIG, putBlob(repo, config), config.size.toLong()),
                layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, putBlob(repo, layer), layer.size.toLong())),
            ).encode()
            Descriptor(
                MediaTypes.OCI_MANIFEST,
                putManifest(repo, MediaTypes.OCI_MANIFEST, manifest),
                manifest.size.toLong(),
                platform = platform,
            )
        }
        val index = ImageIndex(MediaTypes.OCI_INDEX, descriptors.values.toList()).encode()
        return putManifest(repo, MediaTypes.OCI_INDEX, index, tag) to descriptors.mapValues { it.value.digest }
    }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path
        rawJson[path]?.let { (status, json) ->
            val body = json.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            return
        }
        if (path == "/v2/" || path == "/v2") {
            ex.sendResponseHeaders(200, -1)
            return
        }
        val rest = path.removePrefix("/v2/")
        when {
            rest.endsWith("/tags/list") -> {
                val repo = rest.removeSuffix("/tags/list")
                val tags = tagsByRepo[repo]?.sorted().orEmpty()
                val body = """{"name":"$repo","tags":[${tags.joinToString(",") { "\"$it\"" }}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            "/manifests/" in rest -> handleManifest(ex, rest)

            "/blobs/uploads" in rest -> handleUpload(ex, rest)

            "/blobs/" in rest -> handleBlob(ex, rest)

            else -> ex.sendResponseHeaders(404, -1)
        }
    }

    private fun handleManifest(ex: HttpExchange, rest: String) {
        val (repo, ref) = rest.split("/manifests/", limit = 2)
        when (ex.requestMethod) {
            "GET", "HEAD" -> {
                val entry = manifests["$repo/$ref"] ?: return ex.sendResponseHeaders(404, -1)
                val digest = Digest.of(entry.second).toString()
                ex.responseHeaders.add("Content-Type", entry.first)
                ex.responseHeaders.add("Docker-Content-Digest", digest)
                ex.responseHeaders.add("Content-Length", entry.second.size.toString())
                if (ex.requestMethod == "HEAD") {
                    ex.sendResponseHeaders(200, -1)
                } else {
                    ex.sendResponseHeaders(200, entry.second.size.toLong())
                    ex.responseBody.use { it.write(entry.second) }
                }
            }

            "PUT" -> {
                val bytes = ex.requestBody.readAllBytes()
                val mediaType = ex.requestHeaders.getFirst("Content-Type") ?: MediaTypes.OCI_MANIFEST
                val digest = Digest.of(bytes).toString()
                manifests["$repo/$digest"] = mediaType to bytes
                manifests["$repo/$ref"] = mediaType to bytes
                if (!ref.startsWith("sha256:")) {
                    tagsByRepo.getOrPut(repo) { ConcurrentHashMap.newKeySet() } += ref
                }
                ex.responseHeaders.add("Docker-Content-Digest", digest)
                ex.sendResponseHeaders(201, -1)
            }

            "DELETE" -> {
                val refused = tagDeleteStatus?.takeIf { !ref.startsWith("sha256:") }
                if (refused != null) return ex.sendResponseHeaders(refused, -1)
                val removed = manifests.remove("$repo/$ref")
                if (removed == null) {
                    ex.sendResponseHeaders(404, -1)
                } else {
                    tagsByRepo[repo]?.remove(ref)
                    ex.sendResponseHeaders(202, -1)
                }
            }

            else -> ex.sendResponseHeaders(405, -1)
        }
    }

    private fun handleBlob(ex: HttpExchange, rest: String) {
        val (repo, digest) = rest.split("/blobs/", limit = 2)
        val bytes = blobs["$repo/$digest"] ?: return ex.sendResponseHeaders(404, -1)
        if (ex.requestMethod == "GET") blobDownloads.merge(digest, 1, Int::plus)
        ex.responseHeaders.add("Content-Type", "application/octet-stream")
        if (ex.requestMethod == "HEAD") {
            ex.responseHeaders.add("Content-Length", bytes.size.toString())
            ex.sendResponseHeaders(200, -1)
        } else {
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    private fun handleUpload(ex: HttpExchange, rest: String) {
        val repo = rest.substringBefore("/blobs/uploads")
        when (ex.requestMethod) {
            "POST" -> {
                ex.requestBody.readAllBytes()
                val query = ex.requestURI.rawQuery.orEmpty()
                if ("mount=" in query && "from=" in query) {
                    val digest = URLDecoder.decode(
                        query.substringAfter("mount=").substringBefore("&"),
                        StandardCharsets.UTF_8,
                    )
                    val from = URLDecoder.decode(
                        query.substringAfter("from=").substringBefore("&"),
                        StandardCharsets.UTF_8,
                    )
                    val mounted = blobs["$from/$digest"]
                    if (mounted != null) {
                        blobs["$repo/$digest"] = mounted
                        ex.responseHeaders.add("Location", "/v2/$repo/blobs/$digest")
                        ex.responseHeaders.add("Docker-Content-Digest", digest)
                        ex.sendResponseHeaders(201, -1)
                        return
                    }
                }
                val id = UUID.randomUUID().toString()
                uploads[id] = ByteArrayOutputStream()
                ex.responseHeaders.add("Location", "/v2/$repo/blobs/uploads/$id")
                ex.responseHeaders.add("Range", "0-0")
                ex.sendResponseHeaders(202, -1)
            }

            "PATCH" -> {
                val id = rest.substringAfterLast("/")
                val buf = uploads[id] ?: return ex.sendResponseHeaders(404, -1)
                buf.write(ex.requestBody.readAllBytes())
                ex.responseHeaders.add("Location", "/v2/$repo/blobs/uploads/$id")
                ex.responseHeaders.add("Range", "0-${(buf.size() - 1).coerceAtLeast(0)}")
                ex.sendResponseHeaders(202, -1)
            }

            "PUT" -> {
                val id = rest.substringAfterLast("/")
                val buf = uploads.remove(id) ?: ByteArrayOutputStream()
                buf.write(ex.requestBody.readAllBytes())
                val data = buf.toByteArray()
                val rawDigest = ex.requestURI.rawQuery?.substringAfter("digest=")?.substringBefore("&")
                val digest = rawDigest?.let { URLDecoder.decode(it, StandardCharsets.UTF_8) }
                    ?: Digest.of(data).toString()
                blobs["$repo/$digest"] = data
                ex.responseHeaders.add("Location", "/v2/$repo/blobs/$digest")
                ex.responseHeaders.add("Docker-Content-Digest", digest)
                ex.sendResponseHeaders(201, -1)
            }

            else -> ex.sendResponseHeaders(405, -1)
        }
    }

    override fun close() {
        val _ = runCatching { proxy.close() }
        server.stop(0)
    }
}
