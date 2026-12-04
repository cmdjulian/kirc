package de.cmdjulian.kirc.client

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ErrorCode
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.Recorded
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.RequestBody
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.transport.respond
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Protocol tests of [RegistryClient] against a mock registry. */
@Timeout(60)
class RegistryClientTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val repository = RepositoryRef(registry, Repository("foo/bar"))
    private val toClose = CopyOnWriteArrayList<AutoCloseable>()
    private val routes = ConcurrentHashMap<String, (HttpExchange) -> Unit>()
    private val client by lazy { client() }

    init {
        server.handler = { exchange ->
            val key = "${exchange.requestMethod} ${exchange.requestURI.rawPath}"
            val route = routes[key]
            when {
                route != null -> route(exchange)
                key == "GET /v2/" -> exchange.respond(200)
                else -> exchange.json(404, """{"errors":[{"code":"NAME_UNKNOWN","message":"no route $key"}]}""")
            }
        }
    }

    @AfterEach
    fun close() {
        toClose.reversed().forEach { it.close() }
        server.close()
    }

    private fun client(configure: RegistryClient.Builder.() -> Unit = {}): RegistryClient = RegistryClient.builder()
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(1)
        .apply(configure)
        .build()
        .also { toClose += it }

    private fun route(method: String, path: String, handler: (HttpExchange) -> Unit) {
        routes["$method $path"] = handler
    }

    private fun requests(method: String, path: String): List<Recorded> = server.requests.filter { it.method == method && it.path == path }

    private fun manifestPath(reference: String) = "/v2/foo/bar/manifests/$reference"

    private fun blobPath(digest: Digest) = "/v2/foo/bar/blobs/$digest"

    // ------------------------------------------------------------------------------------------------------ ping

    @Test
    fun `ping reports the auth schemes of a 401`() {
        route("GET", "/v2/") {
            it.respond(
                401,
                "",
                "WWW-Authenticate" to "Bearer realm=\"${server.uri("/token")}\",service=\"test\"",
                "WWW-Authenticate" to "Basic realm=\"test\"",
                "Docker-Distribution-API-Version" to "registry/2.0",
            )
        }

        val result = client.ping(registry)

        assertThat(result.statusCode).isEqualTo(401)
        assertThat(result.requiresAuthentication).isTrue()
        assertThat(result.authSchemes).containsExactly("bearer", "basic")
        assertThat(result.apiVersion).isEqualTo("registry/2.0")
        assertThat(result.endpoint).isEqualTo(server.base)
    }

    @Test
    fun `ping of a server that is no registry fails`() {
        route("GET", "/v2/") { it.respond(404, "not here") }

        assertThatThrownBy { client.ping(registry) }.isInstanceOf(NotFoundException::class.java)
    }

    // ------------------------------------------------------------------------------------------------ pagination

    @Test
    fun `tags follow relative and absolute Link headers`() {
        route("GET", "/v2/foo/bar/tags/list") { exchange ->
            when (exchange.requestURI.rawQuery) {
                null -> exchange.json(200, """{"name":"foo/bar","tags":["a","b"]}""", "Link" to "</v2/foo/bar/tags/list?n=2&last=b>; rel=\"next\"")
                "n=2&last=b" -> exchange.json(200, """{"name":"foo/bar","tags":["c","d"]}""", "Link" to "<${server.base}/v2/foo/bar/tags/list?n=2&last=d>; rel=next")
                "n=2&last=d" -> exchange.json(200, """{"name":"foo/bar","tags":["e"]}""")
                else -> exchange.respond(400)
            }
        }

        assertThat(client.tags(repository)).containsExactly("a", "b", "c", "d", "e")
        assertThat(requests("GET", "/v2/foo/bar/tags/list")).hasSize(3)
    }

    @Test
    fun `tag pages send n and last and return the last of the next link`() {
        route("GET", "/v2/foo/bar/tags/list") { exchange ->
            when (exchange.requestURI.rawQuery) {
                "n=2" -> exchange.json(200, """{"name":"foo/bar","tags":["a","b"]}""", "Link" to "</v2/foo/bar/tags/list?last=b&n=2>; rel=\"next\"")
                "n=2&last=b" -> exchange.json(200, """{"name":"foo/bar","tags":["c"]}""")
                else -> exchange.respond(400)
            }
        }

        val first = client.tagPage(repository, 2)
        val second = client.tagPage(repository, 2, first.last)

        assertThat(first.items).containsExactly("a", "b")
        assertThat(first.last).isEqualTo("b")
        assertThat(first.hasMore).isTrue()
        assertThat(second.items).containsExactly("c")
        assertThat(second.hasMore).isFalse()
    }

    @Test
    fun `a next link without last continues after the last item, null tags are empty`() {
        route("GET", "/v2/foo/bar/tags/list") { exchange ->
            if (exchange.requestURI.rawQuery == "n=1") {
                exchange.json(200, """{"name":"foo/bar","tags":["x"]}""", "Link" to "</v2/foo/bar/tags/list?cursor=opaque>; rel=\"next\"")
            } else {
                exchange.json(200, """{"name":"foo/bar","tags":null}""")
            }
        }

        assertThat(client.tagPage(repository, 1).last).isEqualTo("x")
        assertThat(client.tagPage(repository, 1, "x").items).isEmpty()
    }

    @Test
    fun `catalog follows links and stops on a repeated link`() {
        route("GET", "/v2/_catalog") { exchange ->
            if (exchange.requestURI.rawQuery == null) {
                exchange.json(200, """{"repositories":["a/b","c"]}""", "Link" to "</v2/_catalog?last=c>; rel=\"next\"")
            } else {
                exchange.json(200, """{"repositories":["d"]}""", "Link" to "</v2/_catalog?last=c>; rel=\"next\"")
            }
        }

        assertThat(client.catalog(registry)).containsExactly("a/b", "c", "d")
        assertThat(client.catalogPage(registry, 5).last).isEqualTo("c")
    }

    @Test
    fun `Link header parsing`() {
        assertThat(Protocol.nextLink(listOf("</a>; rel=\"prev\", </b?x=1,2>; rel=\"next\""))).isEqualTo("/b?x=1,2")
        assertThat(Protocol.nextLink(listOf("</a>; rel=\"prev\"", "<https://h/b>;rel=next"))).isEqualTo("https://h/b")
        assertThat(Protocol.nextLink(listOf("</a>; title=\"x, y; rel=next\"; rel=\"first next\""))).isEqualTo("/a")
        assertThat(Protocol.nextLink(listOf("</a>; REL=\"NEXT\""))).isEqualTo("/a")
        assertThat(Protocol.nextLink(listOf("</a>; rel=\"prev\""))).isNull()
        assertThat(Protocol.nextLink(listOf("garbage", "<unclosed"))).isNull()
        assertThat(Protocol.nextLink(emptyList())).isNull()
    }

    @Test
    fun `upload ranges and query merging`() {
        assertThat(Protocol.uploadOffset("0-0", 0)).isEqualTo(0)
        assertThat(Protocol.uploadOffset("0-0", 1)).isEqualTo(1)
        assertThat(Protocol.uploadOffset("0-99", 0)).isEqualTo(100)
        assertThat(Protocol.uploadOffset("bytes=0-99", 0)).isEqualTo(100)
        assertThat(Protocol.uploadOffset("0--1", 0)).isEqualTo(0)
        assertThat(Protocol.uploadOffset("nonsense", 5)).isNull()
        assertThat(Protocol.uploadOffset(null, 5)).isNull()

        val digest = Digest.of(byteArrayOf(1))
        assertThat(Protocol.withQueryParameter(java.net.URI("http://h:1/u/1?_state=a%2Bb&x=1"), "digest", digest.toString()).toString())
            .isEqualTo("http://h:1/u/1?_state=a%2Bb&x=1&digest=sha256%3A${digest.hex}")
        assertThat(Protocol.withQueryParameter(java.net.URI("http://h/u/1"), "digest", "d").toString()).isEqualTo("http://h/u/1?digest=d")
    }

    // ------------------------------------------------------------------------------------------------- manifests

    private val manifestBytes = """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}","config":{"mediaType":"${MediaTypes.OCI_CONFIG}","digest":"${Digest.of(byteArrayOf())}","size":0},"layers":[]}"""
        .encodeToByteArray()
    private val manifestDigest = Digest.of(manifestBytes)

    private fun serveManifest(reference: String, bytes: ByteArray = manifestBytes, withDigest: Boolean = true, digest: Digest = Digest.of(bytes)) {
        route("GET", manifestPath(reference)) {
            val headers = listOfNotNull("Content-Type" to MediaTypes.OCI_MANIFEST, if (withDigest) "Docker-Content-Digest" to digest.toString() else null)
            it.respond(200, bytes, *headers.toTypedArray())
        }
        route("HEAD", manifestPath(reference)) {
            val headers = listOfNotNull("Content-Type" to MediaTypes.OCI_MANIFEST, if (withDigest) "Docker-Content-Digest" to digest.toString() else null)
            headers.forEach { (name, value) -> it.responseHeaders.add(name, value) }
            it.responseHeaders.add("Content-Length", bytes.size.toString())
            it.sendResponseHeaders(200, -1)
        }
    }

    @Test
    fun `manifest requests accept all manifest types in Docker's order`() {
        serveManifest("v1")

        val manifest = client.manifest(repository.withTag("v1"))

        assertThat(manifest.bytes()).isEqualTo(manifestBytes)
        assertThat(manifest.digest).isEqualTo(manifestDigest)
        assertThat(manifest.mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
        assertThat(requests("GET", manifestPath("v1")).single().headers.values("Accept")).containsExactly(
            "application/vnd.docker.distribution.manifest.v2+json, application/vnd.docker.distribution.manifest.list.v2+json, " +
                "application/vnd.oci.image.manifest.v1+json, application/vnd.oci.image.index.v1+json",
        )
    }

    @Test
    fun `head uses the HEAD headers`() {
        serveManifest("v1")

        val descriptor = client.headManifest(repository.withTag("v1"))!!

        assertThat(descriptor).isEqualTo(Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong()))
        assertThat(requests("GET", manifestPath("v1"))).isEmpty()
        assertThat(requests("HEAD", manifestPath("v1")).single().headers["Accept"]).isEqualTo(RegistryClient.MANIFEST_ACCEPT)
    }

    @Test
    fun `head falls back to GET without Docker-Content-Digest`() {
        serveManifest("v1", withDigest = false)

        val descriptor = client.headManifest(repository.withTag("v1"))!!

        assertThat(descriptor).isEqualTo(Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong()))
        assertThat(requests("GET", manifestPath("v1"))).hasSize(1)
    }

    @Test
    fun `head of a missing manifest is null, get throws NotFound with the error codes`() {
        route("HEAD", manifestPath("nope")) { it.respond(404) }
        route("GET", manifestPath("nope")) { it.json(404, """{"errors":[{"code":"MANIFEST_UNKNOWN","message":"unknown"}]}""") }

        assertThat(client.headManifest(repository.withTag("nope"))).isNull()
        assertThatThrownBy { client.manifest(repository.withTag("nope")) }
            .isInstanceOfSatisfying(NotFoundException::class.java) { assertThat(it.errorCodes).containsExactly(ErrorCode.MANIFEST_UNKNOWN) }
    }

    @Test
    fun `a manifest fetched by digest is verified`() {
        val other = Digest.of(byteArrayOf(42))
        serveManifest(other.toString(), withDigest = false)

        assertThatThrownBy { client.manifest(repository.withDigest(other)) }
            .isInstanceOfSatisfying(DigestMismatchException::class.java) {
                assertThat(it.expected).isEqualTo(other)
                assertThat(it.actual).isEqualTo(manifestDigest)
            }
    }

    @Test
    fun `a manifest fetched by tag is verified against Docker-Content-Digest`() {
        serveManifest("v1", digest = Digest.of(byteArrayOf(1)))
        serveManifest("v2", withDigest = false)

        assertThatThrownBy { client.manifest(repository.withTag("v1")) }.isInstanceOf(DigestMismatchException::class.java)
        assertThat(client.manifest(repository.withTag("v2")).digest).isEqualTo(manifestDigest)
    }

    @Test
    fun `manifests larger than 4 MiB are rejected`() {
        val large = ByteArray(ManifestResponse.MAX_SIZE + 1) { ' '.code.toByte() }
        serveManifest("announced", large)
        route("GET", manifestPath("chunked")) {
            it.sendResponseHeaders(200, 0)
            it.responseBody.use { body -> body.write(large) }
        }

        assertThatThrownBy { client.manifest(repository.withTag("announced")) }
            .isInstanceOf(InvalidManifestException::class.java).hasMessageContaining("too large")
        assertThatThrownBy { client.manifest(repository.withTag("chunked")) }
            .isInstanceOf(InvalidManifestException::class.java).hasMessageContaining("too large")
    }

    @Test
    fun `putManifest sends the exact bytes and reads OCI-Subject`() {
        val received = CopyOnWriteArrayList<ByteArray>()
        val subject = Digest.of(byteArrayOf(7))
        route("PUT", manifestPath("v1")) {
            received += it.requestBody.readAllBytes()
            it.respond(201, "", "Docker-Content-Digest" to manifestDigest.toString(), "OCI-Subject" to subject.toString())
        }
        route("PUT", manifestPath(manifestDigest.toString())) {
            received += it.requestBody.readAllBytes()
            it.respond(201, "", "Docker-Content-Digest" to Digest.of(byteArrayOf(9)).toString())
        }

        val pushed = client.putManifest(repository.withTag("v1"), manifestBytes, MediaTypes.OCI_MANIFEST)

        assertThat(pushed.digest).isEqualTo(manifestDigest)
        assertThat(pushed.subject).isEqualTo(subject)
        assertThat(pushed.toDescriptor()).isEqualTo(Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong()))
        assertThat(received.single()).isEqualTo(manifestBytes)
        assertThat(requests("PUT", manifestPath("v1")).single().headers["Content-Type"]).isEqualTo(MediaTypes.OCI_MANIFEST)

        // by digest: the registry reporting another digest is a mismatch
        assertThatThrownBy { client.putManifest(repository.withDigest(manifestDigest), manifestBytes, MediaTypes.OCI_MANIFEST) }
            .isInstanceOf(DigestMismatchException::class.java)
        // bytes not matching the reference are not sent at all
        assertThatThrownBy { client.putManifest(repository.withDigest(subject), manifestBytes, MediaTypes.OCI_MANIFEST) }
            .isInstanceOf(DigestMismatchException::class.java)
        assertThat(requests("PUT", manifestPath(subject.toString()))).isEmpty()
    }

    @Test
    fun `deleting a tag resolves it to the digest first`() {
        serveManifest("v1")
        route("DELETE", manifestPath(manifestDigest.toString())) { it.respond(202) }

        client.deleteManifest(repository.withTag("v1"))

        assertThat(server.requests.map { "${it.method} ${it.path}" }.filter { it.contains("manifests") })
            .containsExactly("HEAD ${manifestPath("v1")}", "DELETE ${manifestPath(manifestDigest.toString())}")
    }

    @Test
    fun `deletes the registry does not support are reported clearly`() {
        route("DELETE", manifestPath(manifestDigest.toString())) {
            it.json(405, """{"errors":[{"code":"UNSUPPORTED","message":"The operation is unsupported."}]}""")
        }
        route("DELETE", blobPath(manifestDigest)) { it.json(400, """{"errors":[{"code":"UNSUPPORTED"}]}""") }

        assertThatThrownBy { client.deleteManifest(repository.withDigest(manifestDigest)) }
            .isInstanceOfSatisfying(UnexpectedStatusException::class.java) {
                assertThat(it.statusCode).isEqualTo(405)
                assertThat(it.errorCodes).containsExactly(ErrorCode.UNSUPPORTED)
                assertThat(it.message).contains("does not support deleting manifests")
            }
        assertThatThrownBy { client.deleteBlob(repository, manifestDigest) }
            .isInstanceOf(UnexpectedStatusException::class.java).hasMessageContaining("does not support deleting blobs")
        assertThatThrownBy { client.deleteManifest(repository.withTag("missing")) }.isInstanceOf(NotFoundException::class.java)
    }

    // ----------------------------------------------------------------------------------------------------- blobs

    private val blobContent = Random.nextBytes(200_000)
    private val blobDigest = Digest.of(blobContent)

    @Test
    fun `blob streams are verified`(@TempDir dir: Path) {
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent.copyOf().also { c -> c[5]++ }) }

        client.blob(repository, blobDigest).use { input ->
            assertThatThrownBy { input.readAllBytes() }.isInstanceOf(DigestMismatchException::class.java)
        }
        val target = dir.resolve("blob")
        assertThatThrownBy { client.blob(repository, blobDigest, target) }.isInstanceOf(DigestMismatchException::class.java)
        assertThat(target).doesNotExist()
        assertThatThrownBy { client.blob(repository, blobDigest, BlobReader { it.readNBytes(3) }) }
            .isInstanceOf(DigestMismatchException::class.java)
    }

    @Test
    fun `blob sinks`(@TempDir dir: Path) {
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent) }

        assertThat(client.blob(repository, blobDigest, dir.resolve("blob"))).isEqualTo(blobContent.size.toLong())
        assertThat(Files.readAllBytes(dir.resolve("blob"))).isEqualTo(blobContent)
        val output = ByteArrayOutputStream()
        assertThat(client.blob(repository, blobDigest, output)).isEqualTo(blobContent.size.toLong())
        assertThat(output.toByteArray()).isEqualTo(blobContent)
        assertThat(client.blob(repository, blobDigest, BlobReader { it.readNBytes(4) })).isEqualTo(blobContent.copyOf(4))
    }

    @Test
    fun `a broken blob download is resumed with Range`() {
        val half = blobContent.size / 2
        route("GET", blobPath(blobDigest)) { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            if (range == null) {
                exchange.sendResponseHeaders(200, blobContent.size.toLong())
                exchange.responseBody.write(blobContent, 0, half)
                exchange.responseBody.flush()
                // closing the exchange before the announced length breaks the connection
            } else {
                val start = range.removePrefix("bytes=").substringBefore('-').toInt()
                exchange.responseHeaders.add("Content-Range", "bytes $start-${blobContent.size - 1}/${blobContent.size}")
                exchange.respond(206, blobContent.copyOfRange(start, blobContent.size))
            }
        }

        val content = client { maxAttempts(2) }.blob(repository, blobDigest).use { it.readAllBytes() }

        assertThat(content).isEqualTo(blobContent)
        val gets = requests("GET", blobPath(blobDigest))
        assertThat(gets).hasSize(2)
        assertThat(gets[1].headers["Range"]).matches("bytes=\\d+-")
    }

    @Test
    fun `a resumed download skips what was read if the registry ignores Range`() {
        val count = AtomicInteger()
        route("GET", blobPath(blobDigest)) { exchange ->
            exchange.sendResponseHeaders(200, blobContent.size.toLong())
            if (count.getAndIncrement() == 0) {
                exchange.responseBody.write(blobContent, 0, 1000)
                exchange.responseBody.flush()
            } else {
                exchange.responseBody.use { it.write(blobContent) }
            }
        }

        assertThat(client { maxAttempts(2) }.blob(repository, blobDigest).use { it.readAllBytes() }).isEqualTo(blobContent)
    }

    @Test
    fun `blob ranges`() {
        route("GET", blobPath(blobDigest)) { exchange ->
            val (start, end) = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-')
            val last = end.toIntOrNull() ?: (blobContent.size - 1)
            exchange.responseHeaders.add("Content-Range", "bytes $start-$last/${blobContent.size}")
            exchange.respond(206, blobContent.copyOfRange(start.toInt(), last + 1))
        }

        assertThat(client.blobRange(repository, blobDigest, 100, 50).use { it.readAllBytes() }).isEqualTo(blobContent.copyOfRange(100, 150))
        assertThat(client.blobRange(repository, blobDigest, 1000).use { it.readAllBytes() }).isEqualTo(blobContent.copyOfRange(1000, blobContent.size))
        assertThat(requests("GET", blobPath(blobDigest)).map { it.headers["Range"] }).containsExactly("bytes=100-149", "bytes=1000-")
    }

    @Test
    fun `head and missing blobs`() {
        route("HEAD", blobPath(blobDigest)) {
            it.responseHeaders.add("Content-Length", "123")
            it.sendResponseHeaders(200, -1)
        }

        assertThat(client.headBlob(repository, blobDigest)).isEqualTo(Descriptor("application/octet-stream", blobDigest, 123))
        assertThat(client.headBlob(repository, manifestDigest)).isNull()
        assertThatThrownBy { client.blob(repository, manifestDigest) }.isInstanceOf(NotFoundException::class.java)
    }

    // --------------------------------------------------------------------------------------------------- uploads

    /**
     * A registry accepting uploads at `<prefix><n>` (relative Locations with upload state in the query), storing blobs
     * it receives with a matching digest.
     */
    private inner class Uploads(val prefix: String = "/upload/") {
        val sessions = ConcurrentHashMap<String, ByteArrayOutputStream>()
        val blobs = ConcurrentHashMap<Digest, ByteArray>()
        val counter = AtomicInteger()

        /** Called with the session id and the bytes of every PATCH; returns the status to answer, null to accept. */
        @Volatile
        var onPatch: (String, ByteArray) -> Int? = { _, _ -> null }

        init {
            route("POST", "/v2/foo/bar/blobs/uploads/") { exchange ->
                exchange.requestBody.readAllBytes()
                val id = "${counter.incrementAndGet()}"
                sessions[id] = ByteArrayOutputStream()
                exchange.respond(202, "", "Location" to "$prefix$id?_state=s$id", "Range" to "0-0")
            }
            server.handler.let { previous ->
                server.handler = { exchange ->
                    val path = exchange.requestURI.rawPath
                    if (path.startsWith(prefix) && path.length > prefix.length) handle(exchange) else previous(exchange)
                }
            }
        }

        fun handle(exchange: HttpExchange) {
            val id = exchange.requestURI.rawPath.removePrefix(prefix)
            val session = sessions[id] ?: return exchange.json(404, """{"errors":[{"code":"BLOB_UPLOAD_UNKNOWN"}]}""")
            val range = { "0-${maxOf(session.size() - 1, 0)}" }
            when (exchange.requestMethod) {
                "PATCH" -> {
                    val body = exchange.requestBody.readAllBytes()
                    val start = exchange.requestHeaders.getFirst("Content-Range")?.substringBefore('-')?.toInt()
                    val status = onPatch(id, body)
                    when {
                        status != null -> exchange.respond(status)
                        start != null && start != session.size() -> exchange.respond(416)
                        else -> {
                            session.write(body)
                            exchange.respond(202, "", "Location" to "$prefix$id?_state=p${session.size()}", "Range" to range())
                        }
                    }
                }

                "PUT" -> {
                    session.write(exchange.requestBody.readAllBytes())
                    val digest = Digest.parse(Protocol.queryParameter(exchange.requestURI, "digest")!!)
                    val content = session.toByteArray()
                    if (Digest.of(content) != digest) return exchange.json(400, """{"errors":[{"code":"DIGEST_INVALID"}]}""")
                    blobs[digest] = content
                    sessions.remove(id)
                    exchange.respond(201, "", "Docker-Content-Digest" to digest.toString(), "Location" to blobPath(digest))
                }

                "GET" -> exchange.respond(204, "", "Range" to range(), "Location" to "$prefix$id?_state=g${session.size()}")
                "DELETE" -> {
                    sessions.remove(id)
                    exchange.respond(204)
                }

                else -> exchange.respond(405)
            }
        }
    }

    @Test
    fun `streamed upload computes the digest and keeps the Location query`() {
        val uploads = Uploads()
        val content = Random.nextBytes(300_000)

        val pushed = client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(content) })

        assertThat(pushed.digest).isEqualTo(Digest.of(content))
        assertThat(pushed.size).isEqualTo(content.size.toLong())
        assertThat(pushed.outcome).isEqualTo(PushedBlob.Outcome.UPLOADED)
        assertThat(uploads.blobs[pushed.digest]).isEqualTo(content)
        val patch = server.requests.single { it.method == "PATCH" }
        assertThat(patch.uri.rawQuery).isEqualTo("_state=s1")
        assertThat(patch.headers["Content-Range"]).isNull()
        assertThat(patch.headers["Transfer-Encoding"]).isEqualTo("chunked")
        val put = server.requests.single { it.method == "PUT" }
        assertThat(put.uri.rawQuery).isEqualTo("_state=p300000&digest=sha256%3A${pushed.digest.hex}")
    }

    @Test
    fun `uploads follow an absolute Location to another host`() {
        val other = TestServer.http().also { toClose += it }
        val otherBlobs = CopyOnWriteArrayList<ByteArray>()
        other.handler = { exchange ->
            when (exchange.requestMethod) {
                "PATCH" -> {
                    otherBlobs += exchange.requestBody.readAllBytes()
                    exchange.respond(202, "", "Location" to "/next?token=abc&x=1")
                }
                "PUT" -> exchange.respond(201)
                else -> exchange.respond(405)
            }
        }
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202, "", "Location" to other.uri("/session?token=xyz").toString()) }
        val content = Random.nextBytes(2 * 1024 * 1024)

        val pushed = client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(content) })

        assertThat(otherBlobs.single()).isEqualTo(content)
        assertThat(other.requests.map { "${it.method} ${it.uri}" }).containsExactly(
            "PATCH /session?token=xyz",
            "PUT /next?token=abc&x=1&digest=sha256%3A${pushed.digest.hex}",
        )
        assertThat(other.requests.map { it.headers["Authorization"] }).containsOnlyNulls()
    }

    @Test
    fun `chunked upload resumes from the registry's offset after a 416`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val patches = AtomicInteger()
        uploads.onPatch = { id, body ->
            if (patches.incrementAndGet() == 2) {
                // the registry kept only part of the second chunk and rejects it
                uploads.sessions[id]!!.write(body, 0, 30)
                416
            } else {
                null
            }
        }

        val source = BlobSource.of({ ByteArrayInputStream(content) }, content.size.toLong(), null)
        val pushed = client { chunkSize(300) }.pushBlob(repository, source)

        assertThat(uploads.blobs[pushed.digest]).isEqualTo(content)
        assertThat(server.requests.filter { it.method == "PATCH" }.map { it.headers["Content-Range"] })
            .containsExactly("0-299", "300-599", "330-629", "630-929", "930-999")
        assertThat(server.requests.filter { it.method == "GET" && it.path.startsWith("/upload/") }).hasSize(1)
    }

    @Test
    fun `chunk by chunk with status and cancel`() {
        Uploads()
        val content = Random.nextBytes(500)

        var session = client.startUpload(repository)
        assertThat(session.offset).isZero()
        assertThat(session.location).isEqualTo(server.uri("/upload/1?_state=s1"))
        session = client.uploadChunk(session, RequestBody.Bytes(content.copyOf(200)))
        assertThat(session.offset).isEqualTo(200)
        assertThat(client.uploadStatus(session).offset).isEqualTo(200)
        session = client.uploadChunk(session, RequestBody.Bytes(content.copyOfRange(200, 500)))
        assertThat(client.completeUpload(session, Digest.of(content))).isEqualTo(Digest.of(content))

        val cancelled = client.startUpload(repository)
        client.cancelUpload(cancelled)
        client.cancelUpload(cancelled)
        assertThatThrownBy { client.uploadStatus(cancelled) }.isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `small blobs with known digest are uploaded with POST and PUT`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)

        val pushed = client.pushBlob(repository, BlobSource.of(content))

        assertThat(pushed.outcome).isEqualTo(PushedBlob.Outcome.UPLOADED)
        assertThat(uploads.blobs[Digest.of(content)]).isEqualTo(content)
        assertThat(server.requests.map { it.method }).containsExactly("GET", "HEAD", "POST", "PUT")
    }

    @Test
    fun `existing blobs are not uploaded`() {
        route("HEAD", blobPath(blobDigest)) {
            it.responseHeaders.add("Content-Length", blobContent.size.toString())
            it.sendResponseHeaders(200, -1)
        }

        val pushed = client.pushBlob(repository, BlobSource.of(blobContent))

        assertThat(pushed.outcome).isEqualTo(PushedBlob.Outcome.EXISTED)
        assertThat(server.requests.map { it.method }).doesNotContain("POST")
    }

    @Test
    fun `monolithic upload in one POST, or a session if the registry does not support it`() {
        val content = Random.nextBytes(100)
        val digest = Digest.of(content)
        route("POST", "/v2/foo/bar/blobs/uploads/") {
            assertThat(it.requestBody.readAllBytes()).isEqualTo(content)
            it.respond(201, "", "Docker-Content-Digest" to digest.toString())
        }

        assertThat(client.uploadMonolithic(repository, digest, RequestBody.Bytes(content))).isNull()
        val post = server.requests.single { it.method == "POST" }
        assertThat(post.uri.rawQuery).isEqualTo("digest=sha256%3A${digest.hex}")
        assertThat(post.headers["Content-Type"]).isEqualTo("application/octet-stream")

        // registry:2 does not support it and opens a session instead, the body is not sent again
        val uploads = Uploads()
        val session = client.uploadMonolithic(repository, digest, RequestBody.Bytes(content))!!
        assertThat(server.requests.map { it.method }).doesNotContain("PUT")
        client.completeUpload(session, digest, RequestBody.Bytes(content))
        assertThat(uploads.blobs[digest]).isEqualTo(content)
    }

    @Test
    fun `mounted blobs are not uploaded, a declined mount continues as upload`() {
        val content = Random.nextBytes(100)
        val digest = Digest.of(content)
        val from = RepositoryRef(registry, Repository("other/repo"))
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(201, "", "Docker-Content-Digest" to digest.toString()) }

        assertThat(client.pushBlob(repository, BlobSource.of(content), from).outcome).isEqualTo(PushedBlob.Outcome.MOUNTED)
        assertThat(server.requests.single { it.method == "POST" }.query).containsExactly(
            java.util.Map.entry("mount", listOf(digest.toString())),
            java.util.Map.entry("from", listOf("other/repo")),
        )

        val uploads = Uploads()
        val mount = client.mountBlob(repository, digest, from)
        assertThat(mount.isMounted).isFalse()
        client.cancelUpload(mount.session!!)
        val pushed = client.pushBlob(repository, BlobSource.of(content), from)
        assertThat(pushed.outcome).isEqualTo(PushedBlob.Outcome.UPLOADED)
        assertThat(uploads.blobs[digest]).isEqualTo(content)
        // the upload used the session the declined mount opened
        assertThat(server.requests.filter { it.method == "POST" }).hasSize(3)
        assertThatThrownBy { client.mountBlob(repository, digest, RepositoryRef("other.example", "x")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a wrong digest cancels the upload`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val wrong = Digest.of(byteArrayOf(1))

        assertThatThrownBy { client.pushBlob(repository, BlobSource.of({ ByteArrayInputStream(content) }, null, wrong)) }
            .isInstanceOfSatisfying(DigestMismatchException::class.java) {
                assertThat(it.expected).isEqualTo(wrong)
                assertThat(it.actual).isEqualTo(Digest.of(content))
            }
        assertThat(server.requests.map { it.method }).doesNotContain("PUT").contains("DELETE")
        assertThat(uploads.sessions).isEmpty()
    }

    @Test
    fun `a registry reporting another digest is a mismatch`() {
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202, "", "Location" to "/upload") }
        route("PATCH", "/upload") {
            it.requestBody.readAllBytes()
            it.respond(202, "", "Location" to "/upload")
        }
        route("PUT", "/upload") { it.respond(201, "", "Docker-Content-Digest" to manifestDigest.toString()) }

        assertThatThrownBy { client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(blobContent) }) }
            .isInstanceOf(DigestMismatchException::class.java).hasMessageContaining("registry reports")
    }

    @Test
    fun `an upload response without Location fails clearly`() {
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202) }

        assertThatThrownBy { client.startUpload(repository) }
            .isInstanceOf(UnexpectedStatusException::class.java).hasMessageContaining("without Location")
    }

    // ------------------------------------------------------------------------------------------------- referrers

    private fun descriptor(artifactType: String?) =
        Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(Random.nextBytes(8)), 100, artifactType = artifactType)

    private fun index(vararg descriptors: Descriptor) = ImageIndex(MediaTypes.OCI_INDEX, descriptors.toList()).encode()

    @Test
    fun `referrers follow pages and filter if the registry did not`() {
        val signature = descriptor("application/vnd.example.signature")
        val sbom = descriptor("application/vnd.example.sbom")
        val path = "/v2/foo/bar/referrers/$manifestDigest"
        route("GET", path) { exchange ->
            when (exchange.requestURI.rawQuery) {
                null -> exchange.respond(200, index(signature), "Content-Type" to MediaTypes.OCI_INDEX, "Link" to "<$path?page=2>; rel=\"next\"")
                "page=2" -> exchange.respond(200, index(sbom), "Content-Type" to MediaTypes.OCI_INDEX)
                // ignores the filter and does not claim to apply it
                else -> exchange.respond(200, index(signature, sbom), "Content-Type" to MediaTypes.OCI_INDEX)
            }
        }

        assertThat(client.referrers(repository, manifestDigest)).containsExactly(signature, sbom)
        assertThat(client.referrers(repository, manifestDigest, "application/vnd.example.sbom")).containsExactly(sbom)
        assertThat(requests("GET", path).last().uri.rawQuery).isEqualTo("artifactType=application%2Fvnd.example.sbom")
        assertThat(requests("GET", path).first().headers["Accept"]).isEqualTo(MediaTypes.OCI_INDEX)
    }

    @Test
    fun `referrers trust OCI-Filters-Applied`() {
        val signature = descriptor("application/vnd.example.signature")
        route("GET", "/v2/foo/bar/referrers/$manifestDigest") {
            // a registry claiming to filter is trusted, even if it lies
            it.respond(200, index(signature), "Content-Type" to MediaTypes.OCI_INDEX, "OCI-Filters-Applied" to "artifactType")
        }

        assertThat(client.referrers(repository, manifestDigest, "application/vnd.example.sbom")).containsExactly(signature)
    }

    @Test
    fun `referrers fall back to the referrers tag`() {
        val signature = descriptor("application/vnd.example.signature")
        val sbom = descriptor("application/vnd.example.sbom")
        val bytes = index(signature, sbom)
        route("GET", manifestPath("sha256-${manifestDigest.hex}")) { it.respond(200, bytes, "Content-Type" to MediaTypes.OCI_INDEX) }

        assertThat(client.referrers(repository, manifestDigest)).containsExactly(signature, sbom)
        assertThat(client.referrers(repository, manifestDigest, "application/vnd.example.sbom")).containsExactly(sbom)
        assertThat(client.referrers(repository, blobDigest)).isEmpty()
    }

    // ---------------------------------------------------------------------------------------------------- scopes

    @Test
    fun `every operation requests the smallest scope`() {
        val scopes = CopyOnWriteArrayList<List<String>>()
        route("GET", "/token") {
            scopes += it.requestURI.rawQuery.split('&').filter { p -> p.startsWith("scope=") }
                .map { p -> java.net.URLDecoder.decode(p.removePrefix("scope="), Charsets.UTF_8) }
            it.json(200, """{"token":"t${scopes.size}"}""")
        }
        val challenge = "Bearer realm=\"${server.uri("/token")}\",service=\"test\""
        val previous = server.handler
        server.handler = { exchange ->
            val path = exchange.requestURI.rawPath
            if (path.startsWith("/v2/") && exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.respond(401, "", "WWW-Authenticate" to challenge)
            } else {
                previous(exchange)
            }
        }
        route("GET", "/v2/_catalog") { it.json(200, """{"repositories":[]}""") }
        route("GET", "/v2/foo/bar/tags/list") { it.json(200, """{"tags":[]}""") }
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(201) }
        route("DELETE", blobPath(blobDigest)) { it.respond(202) }
        val client = client { credentials(CredentialProvider.of(Credentials.Basic("u", "p"))) }

        client.catalog(registry)
        client.tags(repository)
        client.mountBlob(repository, blobDigest, RepositoryRef(registry, Repository("other/repo")))
        client.deleteBlob(repository, blobDigest)

        assertThat(scopes).containsExactly(
            listOf("registry:catalog:*"),
            listOf("repository:foo/bar:pull"),
            listOf("repository:foo/bar:pull,push", "repository:other/repo:pull"),
            listOf("repository:foo/bar:delete"),
        )
    }

    // ------------------------------------------------------------------------------------ credentials stay home

    /** The registry requires Basic auth, the client has credentials for it. */
    private fun basicAuthRegistry(): RegistryClient {
        val previous = server.handler
        server.handler = { exchange ->
            if (exchange.requestURI.rawPath.startsWith("/v2/") && exchange.requestHeaders.getFirst("Authorization") == null) {
                exchange.respond(401, "", "WWW-Authenticate" to "Basic realm=\"test\"")
            } else {
                previous(exchange)
            }
        }
        return client { credentials(CredentialProvider.of(registry.value, Credentials.Basic("user", "secret"))) }
    }

    /** Another registry API asking for Basic auth, which must never get the credentials of [registry]. */
    private fun foreignRegistry(handle: (HttpExchange) -> Unit): TestServer = TestServer.http().also { other ->
        toClose += other
        other.handler = { exchange ->
            if (exchange.requestURI.rawPath == "/v2/") {
                exchange.respond(401, "", "WWW-Authenticate" to "Basic realm=\"other\"")
            } else {
                handle(exchange)
            }
        }
    }

    @Test
    fun `builder credentials for one registry or for all`() {
        val basic = "Basic " + java.util.Base64.getEncoder().encodeToString("user:secret".encodeToByteArray())
        val other = TestServer.http().also { toClose += it }
        val otherRepository = RepositoryRef(Registry(other.authority), Repository("foo/bar"))
        for (target in listOf(server, other)) {
            val previous = target.handler
            target.handler = { exchange ->
                when {
                    exchange.requestHeaders.getFirst("Authorization") != basic ->
                        exchange.respond(401, "", "WWW-Authenticate" to "Basic realm=\"test\"")
                    exchange.requestURI.rawPath == "/v2/foo/bar/tags/list" -> exchange.json(200, """{"name":"foo/bar","tags":["a"]}""")
                    else -> previous(exchange)
                }
            }
        }
        fun clientWith(credentials: RegistryClient.Builder.() -> Unit) = client {
            registryHosts(RegistryHosts.builder().endpoint(registry, server.base).endpoint(otherRepository.registry, other.base).build())
            credentials()
        }

        val oneRegistry = clientWith { credentials(registry.value, Credentials.Basic("user", "secret")) }
        assertThat(oneRegistry.tags(repository)).containsExactly("a")
        assertThatThrownBy { oneRegistry.tags(otherRepository) }.isInstanceOf(UnauthorizedException::class.java)
        assertThat(server.requests.map { it.headers["Authorization"] }).contains(basic)
        assertThat(other.requests).isNotEmpty().allSatisfy { assertThat(it.headers["Authorization"]).isNull() }

        val everyRegistry = clientWith { credentials(Credentials.Basic("user", "secret")) }
        assertThat(everyRegistry.tags(otherRepository)).containsExactly("a")
        assertThat(other.requests.map { it.headers["Authorization"] }).contains(basic)
    }

    @Test
    fun `credentials are not sent to an upload Location on another host`() {
        val other = foreignRegistry { exchange ->
            exchange.requestBody.readAllBytes()
            when (exchange.requestMethod) {
                "PATCH" -> exchange.respond(202, "", "Location" to "/v2/foo/bar/blobs/uploads/x?state=2")
                "PUT" -> exchange.respond(201)
                else -> exchange.respond(405)
            }
        }
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202, "", "Location" to other.uri("/v2/foo/bar/blobs/uploads/x").toString()) }
        val client = basicAuthRegistry()

        client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(Random.nextBytes(1000)) })

        assertThat(requests("POST", "/v2/foo/bar/blobs/uploads/").last().headers["Authorization"]).startsWith("Basic ")
        assertThat(other.requests.map { it.method }).containsExactly("PATCH", "PUT")
        assertThat(other.requests.map { it.headers["Authorization"] }).containsOnlyNulls()
    }

    @Test
    fun `credentials are not sent to a Link on another host`() {
        val other = foreignRegistry { it.json(200, """{"name":"foo/bar","tags":["c"]}""") }
        route("GET", "/v2/foo/bar/tags/list") {
            it.json(200, """{"name":"foo/bar","tags":["a","b"]}""", "Link" to "<${other.uri("/v2/foo/bar/tags/list?last=b")}>; rel=\"next\"")
        }
        val client = basicAuthRegistry()

        assertThat(client.tags(repository)).containsExactly("a", "b", "c")
        assertThat(other.requests.map { it.path }).containsExactly("/v2/foo/bar/tags/list")
        assertThat(other.requests.map { it.headers["Authorization"] }).containsOnlyNulls()
    }

    // ---------------------------------------------------------------------------------------------- error paths

    @Test
    fun `head by digest fails if the registry reports another digest`() {
        serveManifest(manifestDigest.toString(), digest = blobDigest)

        assertThatThrownBy { client.headManifest(repository.withDigest(manifestDigest)) }
            .isInstanceOfSatisfying(DigestMismatchException::class.java) {
                assertThat(it.expected).isEqualTo(manifestDigest)
                assertThat(it.actual).isEqualTo(blobDigest)
            }
    }

    @Test
    fun `head falls back to GET without Content-Length`() {
        serveManifest("v1")
        route("HEAD", manifestPath("v1")) {
            it.responseHeaders.add("Content-Type", MediaTypes.OCI_MANIFEST)
            it.responseHeaders.add("Docker-Content-Digest", manifestDigest.toString())
            it.responseHeaders.add("Transfer-Encoding", "chunked")
            it.sendResponseHeaders(200, -1)
        }

        assertThat(client.headManifest(repository.withTag("v1")))
            .isEqualTo(Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong()))
        assertThat(requests("GET", manifestPath("v1"))).hasSize(1)
    }

    @Test
    fun `a blob download to an existing file leaves it alone on failure`(@TempDir dir: Path) {
        val target = Files.writeString(dir.resolve("blob"), "old")
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent.copyOf().also { c -> c[5]++ }) }

        assertThatThrownBy { client.blob(repository, manifestDigest, target) }.isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { client.blob(repository, blobDigest, target) }.isInstanceOf(DigestMismatchException::class.java)
        assertThat(target).hasContent("old")
        assertThat(Files.list(dir).use { it.count() }).isEqualTo(1)
    }

    @Test
    fun `closing a blob stream early aborts instead of downloading the rest`() {
        // the wrong digest makes reading the rest fail: closing must not read it
        val wrong = Digest.of(byteArrayOf(1))
        route("GET", blobPath(wrong)) { it.respond(200, blobContent) }

        client.blob(repository, wrong).use { assertThat(it.read()).isEqualTo(blobContent[0].toInt() and 0xff) }
        val failure = IllegalStateException("reader failed")
        assertThatThrownBy { client.blob(repository, wrong, BlobReader { input -> input.readNBytes(10); throw failure }) }.isSameAs(failure)
        // reading to the end verifies
        assertThatThrownBy { client.blob(repository, wrong).use { it.readAllBytes() } }.isInstanceOf(DigestMismatchException::class.java)
        // a reader stopping early gets the rest verified
        assertThatThrownBy { client.blob(repository, wrong, BlobReader { it.readNBytes(10) }) }.isInstanceOf(DigestMismatchException::class.java)
    }

    @Test
    fun `chunked upload restarts from 0 when the registry lost everything`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val patches = AtomicInteger()
        uploads.onPatch = { id, _ ->
            if (patches.incrementAndGet() == 2) {
                // the registry dropped what it had: its status says Range 0-0
                uploads.sessions[id]!!.reset()
                416
            } else {
                null
            }
        }

        val source = BlobSource.of({ ByteArrayInputStream(content) }, content.size.toLong(), null)
        val pushed = client { chunkSize(300) }.pushBlob(repository, source)

        assertThat(uploads.blobs[pushed.digest]).isEqualTo(content)
        assertThat(server.requests.filter { it.method == "PATCH" }.map { it.headers["Content-Range"] })
            .containsExactly("0-299", "300-599", "0-299", "300-599", "600-899", "900-999")
    }

    @Test
    fun `chunked upload stops if the registry makes no progress or confirms too much`() {
        val confirmed = AtomicInteger()
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202, "", "Location" to "/upload") }
        route("PATCH", "/upload") {
            it.requestBody.readAllBytes()
            if (confirmed.get() == 0) it.respond(416) else it.respond(202, "", "Range" to "0-${confirmed.get()}")
        }
        route("GET", "/upload") { it.respond(204, "", "Range" to "0-0") }
        route("DELETE", "/upload") { it.respond(204) }
        val client = client { chunkSize(300) }
        val source = BlobSource.of({ ByteArrayInputStream(ByteArray(1000)) }, 1000, null)

        assertThatThrownBy { client.pushBlob(repository, source) }
            .isInstanceOf(UnexpectedStatusException::class.java).hasMessageContaining("makes no progress at offset 0")
        assertThat(requests("PATCH", "/upload")).hasSize(4)
        assertThat(requests("DELETE", "/upload")).hasSize(1)

        confirmed.set(5000)
        assertThatThrownBy { client.pushBlob(repository, source) }
            .isInstanceOf(UnexpectedStatusException::class.java).hasMessageContaining("registry confirmed 5001 of 1000 bytes")
    }

    @Test
    fun `a streamed upload sent again after a 401 digests the stream that was sent last`() {
        val uploads = Uploads("/v2/foo/bar/blobs/uploads/")
        val content = Random.nextBytes(300_000)
        val tokens = AtomicInteger()
        val patches = AtomicInteger()
        route("GET", "/token") { it.json(200, """{"token":"t${tokens.incrementAndGet()}"}""") }
        val challenge = "Bearer realm=\"${server.uri("/token")}\",service=\"test\""
        val previous = server.handler
        server.handler = { exchange ->
            val path = exchange.requestURI.rawPath
            val unauthorized = exchange.requestHeaders.getFirst("Authorization") == null ||
                // the first PATCH arrives with a token the registry no longer accepts
                (exchange.requestMethod == "PATCH" && patches.incrementAndGet() == 1)
            if (path.startsWith("/v2/") && unauthorized) {
                exchange.requestBody.readAllBytes()
                exchange.respond(401, "", "WWW-Authenticate" to challenge)
            } else {
                previous(exchange)
            }
        }
        val client = client { credentials(CredentialProvider.of(Credentials.Basic("u", "p"))) }

        val pushed = client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(content) })

        assertThat(pushed.digest).isEqualTo(Digest.of(content))
        assertThat(pushed.size).isEqualTo(content.size.toLong())
        assertThat(uploads.blobs[pushed.digest]).isEqualTo(content)
        assertThat(server.requests.filter { it.method == "PATCH" }).hasSize(2)
    }

    @Test
    fun `a blob the registry rejects as DIGEST_INVALID is a digest mismatch`(@TempDir dir: Path) {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val wrong = Digest.of(byteArrayOf(1))

        assertThatThrownBy { client.pushBlob(repository, BlobSource.of(Files.write(dir.resolve("blob"), content), wrong)) }
            .isInstanceOfSatisfying(DigestMismatchException::class.java) {
                assertThat(it.expected).isEqualTo(wrong)
                assertThat(it.actual).isNull()
                assertThat(it.message).contains("DIGEST_INVALID")
            }
        assertThat(uploads.sessions).isEmpty()
    }

    @Test
    fun `a source with another size than declared fails`() {
        Uploads()
        val content = Random.nextBytes(1000)

        for (declared in listOf(content.size + 1L, content.size - 1L)) {
            assertThatThrownBy { client.pushBlob(repository, BlobSource.of({ ByteArrayInputStream(content) }, declared, null)) }
                .isInstanceOf(DigestMismatchException::class.java).hasMessageContaining("size mismatch")
        }
        assertThat(server.requests.map { it.method }).doesNotContain("PUT")
    }

    @Test
    fun `a failing later referrers page fails instead of falling back`() {
        val path = "/v2/foo/bar/referrers/$manifestDigest"
        route("GET", path) { exchange ->
            if (exchange.requestURI.rawQuery == null) {
                exchange.respond(200, index(descriptor(null)), "Content-Type" to MediaTypes.OCI_INDEX, "Link" to "<$path?page=2>; rel=\"next\"")
            } else {
                exchange.json(500, """{"errors":[{"code":"UNKNOWN"}]}""")
            }
        }

        assertThatThrownBy { client.referrers(repository, manifestDigest) }
            .isInstanceOfSatisfying(UnexpectedStatusException::class.java) { assertThat(it.statusCode).isEqualTo(500) }
        assertThat(server.requests.filter { it.path.contains("/manifests/") }).isEmpty()
    }

    @Test
    fun `malformed list responses are unexpected statuses`() {
        route("GET", "/v2/foo/bar/tags/list") { it.json(200, "[]") }
        route("GET", "/v2/_catalog") { it.respond(200, ByteArray(16 * 1024 * 1024 + 1) { ' '.code.toByte() }) }

        assertThatThrownBy { client.tags(repository) }
            .isInstanceOf(UnexpectedStatusException::class.java).hasMessageContaining("not a JSON object")
        assertThatThrownBy { client.catalog(registry) }
            .isInstanceOf(UnexpectedStatusException::class.java).hasMessageContaining("list too large")
    }
}
