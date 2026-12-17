package de.cmdjulian.kirc.client

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.NetworkException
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
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.Recorded
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.RequestBody
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainOnlyNulls
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.longs.shouldBeZero
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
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

        result.statusCode shouldBe 401
        result.requiresAuthentication.shouldBeTrue()
        result.authSchemes.shouldContainExactly("bearer", "basic")
        result.apiVersion shouldBe "registry/2.0"
        result.endpoint shouldBe server.base
    }

    @Test
    fun `ping of a server that is no registry fails`() {
        route("GET", "/v2/") { it.respond(404, "not here") }

        shouldThrow<NotFoundException> { client.ping(registry) }
    }

    // ------------------------------------------------------------------------------------------------ pagination

    @Test
    fun `tags follow relative and absolute Link headers`() {
        route("GET", "/v2/foo/bar/tags/list") { exchange ->
            when (exchange.requestURI.rawQuery) {
                null -> exchange.json(
                    200,
                    """{"name":"foo/bar","tags":["a","b"]}""",
                    "Link" to "</v2/foo/bar/tags/list?n=2&last=b>; rel=\"next\"",
                )

                "n=2&last=b" -> exchange.json(
                    200,
                    """{"name":"foo/bar","tags":["c","d"]}""",
                    "Link" to "<${server.base}/v2/foo/bar/tags/list?n=2&last=d>; rel=next",
                )

                "n=2&last=d" -> exchange.json(200, """{"name":"foo/bar","tags":["e"]}""")

                else -> exchange.respond(400)
            }
        }

        client.tags(repository).shouldContainExactly("a", "b", "c", "d", "e")
        requests("GET", "/v2/foo/bar/tags/list") shouldHaveSize 3
    }

    @Test
    fun `tag pages send n and last and return the last of the next link`() {
        route("GET", "/v2/foo/bar/tags/list") { exchange ->
            when (exchange.requestURI.rawQuery) {
                "n=2" -> exchange.json(
                    200,
                    """{"name":"foo/bar","tags":["a","b"]}""",
                    "Link" to "</v2/foo/bar/tags/list?last=b&n=2>; rel=\"next\"",
                )

                "n=2&last=b" -> exchange.json(200, """{"name":"foo/bar","tags":["c"]}""")

                else -> exchange.respond(400)
            }
        }

        val first = client.tagPage(repository, 2)
        val second = client.tagPage(repository, 2, first.last)

        first.items.shouldContainExactly("a", "b")
        first.last shouldBe "b"
        first.hasMore.shouldBeTrue()
        second.items.shouldContainExactly("c")
        second.hasMore.shouldBeFalse()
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

        client.tagPage(repository, 1).last shouldBe "x"
        client.tagPage(repository, 1, "x").items.shouldBeEmpty()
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

        client.catalog(registry).shouldContainExactly("a/b", "c", "d")
        client.catalogPage(registry, 5).last shouldBe "c"
    }

    @Test
    fun `a query-only next link keeps the path of the page`() {
        route("GET", "/v2/foo/bar/tags/list") { exchange ->
            when (exchange.requestURI.rawQuery) {
                null -> exchange.json(200, """{"name":"foo/bar","tags":["a"]}""", "Link" to "<?n=1&last=a>; rel=\"next\"")
                "n=1&last=a" -> exchange.json(200, """{"name":"foo/bar","tags":["b"]}""")
                else -> exchange.respond(400)
            }
        }

        client.tags(repository).shouldContainExactly("a", "b")
        Protocol.resolve(URI("https://h/v2/r/tags/list"), "?n=1&last=y") shouldBe URI("https://h/v2/r/tags/list?n=1&last=y")
        Protocol.resolve(URI("https://h/v2/r/tags/list?n=1"), "?last=y#f") shouldBe URI("https://h/v2/r/tags/list?last=y#f")
        Protocol.resolve(URI("https://h/v2/r/tags/list"), "list2?x=1") shouldBe URI("https://h/v2/r/tags/list2?x=1")
    }

    @Test
    fun `tags stop with an error when a registry sends more items than a list may hold`() {
        val pageSize = 100_000
        route("GET", "/v2/foo/bar/tags/list") { exchange ->
            val page = Protocol.queryParameter(exchange.requestURI, "page")?.toInt() ?: 0
            val tags = (0 until pageSize).joinToString(",") { "\"t${page}x$it\"" }
            // a Link that changes on every page: the seen-URI check never stops it
            val next = if (page < 12) arrayOf("Link" to "</v2/foo/bar/tags/list?page=${page + 1}>; rel=\"next\"") else emptyArray()
            exchange.json(200, """{"name":"foo/bar","tags":[$tags]}""", *next)
        }

        shouldThrow<UnexpectedStatusException> { client.tags(repository) }.message shouldContain "too many"
        requests("GET", "/v2/foo/bar/tags/list").size shouldBe 11
    }

    @Test
    fun `referrers stop on an empty page even if its Link changes every time`() {
        val path = "/v2/foo/bar/referrers/$manifestDigest"
        val count = AtomicInteger()
        route("GET", path) { exchange ->
            val n = count.incrementAndGet()
            if (n > 50) {
                exchange.respond(500)
            } else {
                exchange.respond(200, index(), "Content-Type" to MediaTypes.OCI_INDEX, "Link" to "<$path?page=$n>; rel=\"next\"")
            }
        }

        client.referrers(repository, manifestDigest).shouldBeEmpty()
        requests("GET", path) shouldHaveSize 1
    }

    @Test
    fun `Link header parsing`() {
        Protocol.nextLink(listOf("</a>; rel=\"prev\", </b?x=1,2>; rel=\"next\"")) shouldBe "/b?x=1,2"
        Protocol.nextLink(listOf("</a>; rel=\"prev\"", "<https://h/b>;rel=next")) shouldBe "https://h/b"
        Protocol.nextLink(listOf("</a>; title=\"x, y; rel=next\"; rel=\"first next\"")) shouldBe "/a"
        Protocol.nextLink(listOf("</a>; REL=\"NEXT\"")) shouldBe "/a"
        Protocol.nextLink(listOf("</a>; rel=\"prev\"")).shouldBeNull()
        Protocol.nextLink(listOf("garbage", "<unclosed")).shouldBeNull()
        Protocol.nextLink(emptyList()).shouldBeNull()
    }

    @Test
    fun `upload ranges and query merging`() {
        Protocol.uploadOffset("0-0", 0) shouldBe 0
        Protocol.uploadOffset("0-0", 1) shouldBe 1
        Protocol.uploadOffset("0-99", 0) shouldBe 100
        Protocol.uploadOffset("bytes=0-99", 0) shouldBe 100
        Protocol.uploadOffset("0--1", 0) shouldBe 0
        Protocol.uploadOffset("nonsense", 5).shouldBeNull()
        Protocol.uploadOffset(null, 5).shouldBeNull()

        val digest = Digest.of(byteArrayOf(1))
        Protocol.withQueryParameter(URI("http://h:1/u/1?_state=a%2Bb&x=1"), "digest", digest.toString()).toString() shouldBe
            "http://h:1/u/1?_state=a%2Bb&x=1&digest=sha256%3A${digest.hex}"
        Protocol.withQueryParameter(URI("http://h/u/1"), "digest", "d").toString() shouldBe "http://h/u/1?digest=d"
    }

    // ------------------------------------------------------------------------------------------------- manifests

    private val manifestBytes =
        """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}","config":{"mediaType":"${MediaTypes.OCI_CONFIG}","digest":"${Digest.of(
            byteArrayOf(),
        )}","size":0},"layers":[]}"""
            .encodeToByteArray()
    private val manifestDigest = Digest.of(manifestBytes)

    private fun serveManifest(
        reference: String,
        bytes: ByteArray = manifestBytes,
        withDigest: Boolean = true,
        digest: Digest = Digest.of(bytes),
    ) {
        route("GET", manifestPath(reference)) {
            val headers =
                listOfNotNull(
                    "Content-Type" to MediaTypes.OCI_MANIFEST,
                    if (withDigest) "Docker-Content-Digest" to digest.toString() else null,
                )
            it.respond(200, bytes, *headers.toTypedArray())
        }
        route("HEAD", manifestPath(reference)) {
            val headers =
                listOfNotNull(
                    "Content-Type" to MediaTypes.OCI_MANIFEST,
                    if (withDigest) "Docker-Content-Digest" to digest.toString() else null,
                )
            headers.forEach { [name, value] -> it.responseHeaders.add(name, value) }
            it.responseHeaders.add("Content-Length", bytes.size.toString())
            it.sendResponseHeaders(200, -1)
        }
    }

    @Test
    fun `manifest requests accept all manifest types in Docker's order`() {
        serveManifest("v1")

        val manifest = client.manifest(repository.withTag(Tag("v1")))

        manifest.bytes() shouldBe manifestBytes
        manifest.digest shouldBe manifestDigest
        manifest.mediaType shouldBe MediaTypes.OCI_MANIFEST
        requests("GET", manifestPath("v1")).single().headers.values("Accept").shouldContainExactly(
            "application/vnd.docker.distribution.manifest.v2+json, application/vnd.docker.distribution.manifest.list.v2+json, " +
                "application/vnd.oci.image.manifest.v1+json, application/vnd.oci.image.index.v1+json",
        )
    }

    @Test
    fun `head uses the HEAD headers`() {
        serveManifest("v1")

        val descriptor = client.headManifest(repository.withTag(Tag("v1")))!!

        descriptor shouldBe Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong())
        requests("GET", manifestPath("v1")).shouldBeEmpty()
        requests("HEAD", manifestPath("v1")).single().headers["Accept"] shouldBe RegistryClient.MANIFEST_ACCEPT
    }

    @Test
    fun `head falls back to GET without Docker-Content-Digest`() {
        serveManifest("v1", withDigest = false)

        val descriptor = client.headManifest(repository.withTag(Tag("v1")))!!

        descriptor shouldBe Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong())
        requests("GET", manifestPath("v1")) shouldHaveSize 1
    }

    @Test
    fun `head of a missing manifest is null, get throws NotFound with the error codes`() {
        route("HEAD", manifestPath("nope")) { it.respond(404) }
        route("GET", manifestPath("nope")) { it.json(404, """{"errors":[{"code":"MANIFEST_UNKNOWN","message":"unknown"}]}""") }

        client.headManifest(repository.withTag(Tag("nope"))).shouldBeNull()
        shouldThrow<NotFoundException> {
            client.manifest(repository.withTag(Tag("nope")))
        }.errorCodes.shouldContainExactly(ErrorCode.MANIFEST_UNKNOWN)
    }

    @Test
    fun `a manifest fetched by digest is verified`() {
        val other = Digest.of(byteArrayOf(42))
        serveManifest(other.toString(), withDigest = false)

        shouldThrow<DigestMismatchException> { client.manifest(repository.withDigest(other)) } should {
            it.expected shouldBe other
            it.actual shouldBe manifestDigest
        }
    }

    @Test
    fun `a manifest fetched by tag is verified against Docker-Content-Digest`() {
        serveManifest("v1", digest = Digest.of(byteArrayOf(1)))
        serveManifest("v2", withDigest = false)

        shouldThrow<DigestMismatchException> { client.manifest(repository.withTag(Tag("v1"))) }
        client.manifest(repository.withTag(Tag("v2"))).digest shouldBe manifestDigest
    }

    @Test
    fun `manifests larger than 4 MiB are rejected`() {
        val large = ByteArray(ManifestResponse.MAX_SIZE + 1) { ' '.code.toByte() }
        serveManifest("announced", large)
        route("GET", manifestPath("chunked")) {
            it.sendResponseHeaders(200, 0)
            it.responseBody.use { body -> body.write(large) }
        }

        shouldThrow<InvalidManifestException> {
            client.manifest(repository.withTag(Tag("announced")))
        }.message shouldContain "too large"
        shouldThrow<InvalidManifestException> {
            client.manifest(repository.withTag(Tag("chunked")))
        }.message shouldContain "too large"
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

        val pushed = client.putManifest(repository.withTag(Tag("v1")), manifestBytes, MediaTypes.OCI_MANIFEST)

        pushed.digest shouldBe manifestDigest
        pushed.subject shouldBe subject
        pushed.toDescriptor() shouldBe Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong())
        received.single() shouldBe manifestBytes
        requests("PUT", manifestPath("v1")).single().headers["Content-Type"] shouldBe MediaTypes.OCI_MANIFEST

        // by digest: the registry reporting another digest is a mismatch
        shouldThrow<DigestMismatchException> {
            client.putManifest(repository.withDigest(manifestDigest), manifestBytes, MediaTypes.OCI_MANIFEST)
        }
        // bytes not matching the reference are not sent at all
        shouldThrow<DigestMismatchException> {
            client.putManifest(repository.withDigest(subject), manifestBytes, MediaTypes.OCI_MANIFEST)
        }
        requests("PUT", manifestPath(subject.toString())).shouldBeEmpty()
    }

    @Test
    fun `deleting a tag resolves it to the digest first`() {
        serveManifest("v1")
        route("DELETE", manifestPath(manifestDigest.toString())) { it.respond(202) }

        client.deleteManifest(repository.withTag(Tag("v1")))

        server.requests.map { "${it.method} ${it.path}" }.filter { it.contains("manifests") }
            .shouldContainExactly("HEAD ${manifestPath("v1")}", "DELETE ${manifestPath(manifestDigest.toString())}")
    }

    @Test
    fun `deleteTag deletes only the tag and reports a registry that deletes by digest only`() {
        route("DELETE", manifestPath("v1")) { it.respond(202) }
        route("DELETE", manifestPath("old")) { it.json(400, """{"errors":[{"code":"DIGEST_INVALID"}]}""") }
        route("DELETE", manifestPath("gone")) { it.json(404, """{"errors":[{"code":"MANIFEST_UNKNOWN"}]}""") }

        client.deleteTag(repository, Tag("v1"))
        server.requests.map { "${it.method} ${it.path}" }.filter { it.contains("manifests") }
            .shouldContainExactly("DELETE ${manifestPath("v1")}")

        shouldThrow<UnexpectedStatusException> { client.deleteTag(repository, Tag("old")) } should {
            it.statusCode shouldBe 400
            it.message shouldContain "does not support deleting tags"
        }
        shouldThrow<NotFoundException> { client.deleteTag(repository, Tag("gone")) }
    }

    @Test
    fun `deletes the registry does not support are reported clearly`() {
        route("DELETE", manifestPath(manifestDigest.toString())) {
            it.json(405, """{"errors":[{"code":"UNSUPPORTED","message":"The operation is unsupported."}]}""")
        }
        route("DELETE", blobPath(manifestDigest)) { it.json(400, """{"errors":[{"code":"UNSUPPORTED"}]}""") }

        shouldThrow<UnexpectedStatusException> { client.deleteManifest(repository.withDigest(manifestDigest)) } should {
            it.statusCode shouldBe 405
            it.errorCodes.shouldContainExactly(ErrorCode.UNSUPPORTED)
            it.message shouldContain "does not support deleting manifests"
        }
        shouldThrow<UnexpectedStatusException> {
            client.deleteBlob(repository, manifestDigest)
        }.message shouldContain "does not support deleting blobs"
        shouldThrow<NotFoundException> { client.deleteManifest(repository.withTag(Tag("missing"))) }
    }

    // ----------------------------------------------------------------------------------------------------- blobs

    private val blobContent = Random.nextBytes(200_000)
    private val blobDigest = Digest.of(blobContent)

    @Test
    fun `blob streams are verified`(@TempDir dir: Path) {
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent.copyOf().also { c -> c[5]++ }) }

        client.blob(repository, blobDigest).use { input ->
            shouldThrow<DigestMismatchException> { input.readAllBytes() }
        }
        val target = dir.resolve("blob")
        shouldThrow<DigestMismatchException> { client.blob(repository, blobDigest, target) }
        target.shouldNotExist()
        shouldThrow<DigestMismatchException> { client.blob(repository, blobDigest) { it.readNBytes(3) } }
    }

    @Test
    fun `blob sinks`(@TempDir dir: Path) {
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent) }

        client.blob(repository, blobDigest, dir.resolve("blob")) shouldBe blobContent.size.toLong()
        Files.readAllBytes(dir.resolve("blob")) shouldBe blobContent
        val output = ByteArrayOutputStream()
        client.blob(repository, blobDigest, output) shouldBe blobContent.size.toLong()
        output.toByteArray() shouldBe blobContent
        client.blob(repository, blobDigest) { it.readNBytes(4) } shouldBe blobContent.copyOf(4)
    }

    @Test
    fun `a blob is downloaded to a target with a long valid file name`(@TempDir dir: Path) {
        // V136: 250 bytes is a valid name (NAME_MAX 255), its temporary file must be too
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent) }
        val target = dir.resolve("b".repeat(250))

        client.blob(repository, blobDigest, target) shouldBe blobContent.size.toLong()

        Files.readAllBytes(target) shouldBe blobContent
    }

    @Test
    fun `a blob downloaded through a symbolic link replaces the file it points to and keeps the link`(@TempDir dir: Path) {
        // W02: the temporary file was renamed onto the link, replacing the link instead of the file
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent) }
        val real = Files.createDirectories(dir.resolve("real")).resolve("blob")
        Files.write(real, byteArrayOf(1, 2, 3))
        val link = Files.createSymbolicLink(dir.resolve("link"), real)

        client.blob(repository, blobDigest, link) shouldBe blobContent.size.toLong()

        Files.isSymbolicLink(link).shouldBeTrue()
        Files.readAllBytes(real) shouldBe blobContent
        Files.list(real.parent).use { it.toList() } shouldContainExactly listOf(real)
    }

    @Test
    fun `a negative expected blob size is treated as unknown`() {
        route("GET", blobPath(blobDigest)) { exchange ->
            // length 0 makes the server stream the body chunked, without Content-Length
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(blobContent) }
        }

        client.readBlob(repository, Descriptor(MediaTypes.OCI_LAYER_TAR, blobDigest, -1)) { it.readAllBytes() } shouldBe blobContent
        client.blob(repository, Descriptor(MediaTypes.OCI_LAYER_TAR, blobDigest, -1)).use { it.readAllBytes() } shouldBe blobContent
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

        content shouldBe blobContent
        val gets = requests("GET", blobPath(blobDigest))
        gets shouldHaveSize 2
        gets[1].headers["Range"] shouldMatch "bytes=\\d+-"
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

        client { maxAttempts(2) }.blob(repository, blobDigest).use { it.readAllBytes() } shouldBe blobContent
    }

    @Test
    fun `blob ranges`() {
        route("GET", blobPath(blobDigest)) { exchange ->
            val [start, end] = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split('-')
            val last = end.toIntOrNull() ?: (blobContent.size - 1)
            exchange.responseHeaders.add("Content-Range", "bytes $start-$last/${blobContent.size}")
            exchange.respond(206, blobContent.copyOfRange(start.toInt(), last + 1))
        }

        client.blobRange(repository, blobDigest, 100, 50).use { it.readAllBytes() } shouldBe blobContent.copyOfRange(100, 150)
        client.blobRange(repository, blobDigest, 1000).use { it.readAllBytes() } shouldBe blobContent.copyOfRange(1000, blobContent.size)
        requests("GET", blobPath(blobDigest)).map { it.headers["Range"] }.shouldContainExactly("bytes=100-149", "bytes=1000-")
    }

    @Test
    fun `a blob range longer than the rest of the blob reads to its end`() {
        // like registry:2 / S3 storage: a malformed range is answered with 416
        route("GET", blobPath(blobDigest)) { exchange ->
            val match = Regex("bytes=(\\d+)-(\\d*)").matchEntire(exchange.requestHeaders.getFirst("Range").orEmpty())
            if (match == null) {
                exchange.respond(416, "", "Content-Range" to "bytes */${blobContent.size}")
            } else {
                val start = match.groupValues[1].toInt()
                val last = match.groupValues[2].toLongOrNull()?.coerceAtMost(blobContent.size - 1L)?.toInt() ?: (blobContent.size - 1)
                exchange.responseHeaders.add("Content-Range", "bytes $start-$last/${blobContent.size}")
                exchange.respond(206, blobContent.copyOfRange(start, last + 1))
            }
        }

        client.blobRange(repository, blobDigest, 10, Long.MAX_VALUE).use { it.readAllBytes() } shouldBe
            blobContent.copyOfRange(10, blobContent.size)
        client.blobRange(repository, blobDigest, 0, Long.MAX_VALUE).use { it.readAllBytes() } shouldBe blobContent
        requests("GET", blobPath(blobDigest)).map { it.headers["Range"] }.shouldContainExactly("bytes=10-", "bytes=0-${Long.MAX_VALUE - 1}")
    }

    /** A registry or CDN that answers every range with at most [cap] bytes, as RFC 9110 allows for a 206. */
    private fun cappedRanges(cap: Int) = route("GET", blobPath(blobDigest)) { exchange ->
        val range = exchange.requestHeaders.getFirst("Range")
        if (range == null) {
            exchange.respond(200, blobContent)
        } else {
            val [start, end] = range.removePrefix("bytes=").split('-')
            val last = minOf(end.toIntOrNull() ?: (blobContent.size - 1), start.toInt() + cap - 1)
            exchange.responseHeaders.add("Content-Range", "bytes $start-$last/${blobContent.size}")
            exchange.respond(206, blobContent.copyOfRange(start.toInt(), last + 1))
        }
    }

    @Test
    fun `a blob range answered with shorter partial responses requests the rest`() {
        cappedRanges(30_000)

        client.blobRange(repository, blobDigest, 500).use { it.readAllBytes() } shouldBe blobContent.copyOfRange(500, blobContent.size)
        client.blobRange(repository, blobDigest, 100, 50_000).use { it.readAllBytes() } shouldBe blobContent.copyOfRange(100, 50_100)
        requests("GET", blobPath(blobDigest)).map { it.headers["Range"] }.take(3)
            .shouldContainExactly("bytes=500-", "bytes=30500-", "bytes=60500-")
    }

    @Test
    fun `a resumed download answered with a shorter partial response requests the rest`() {
        val first = AtomicInteger()
        cappedRanges(30_000)
        val capped = routes.getValue("GET ${blobPath(blobDigest)}")
        route("GET", blobPath(blobDigest)) { exchange ->
            if (first.getAndIncrement() == 0) {
                exchange.sendResponseHeaders(200, blobContent.size.toLong())
                exchange.responseBody.write(blobContent, 0, 1000)
                exchange.responseBody.flush()
                // closing the exchange before the announced length breaks the connection
            } else {
                capped(exchange)
            }
        }

        client { maxAttempts(2) }.blob(repository, blobDigest).use { it.readAllBytes() } shouldBe blobContent
    }

    @Test
    fun `a partial response that ends before its Content-Range end is a network error`() {
        route("GET", blobPath(blobDigest)) { exchange ->
            exchange.responseHeaders.add("Content-Range", "bytes 100-${blobContent.size - 1}/${blobContent.size}")
            // the body is announced (chunked) without a length, so only Content-Range tells it is short
            exchange.sendResponseHeaders(206, 0)
            exchange.responseBody.use { it.write(blobContent, 100, 1000) }
        }

        shouldThrow<NetworkException> { client.blobRange(repository, blobDigest, 100).use { it.readAllBytes() } }
    }

    @Test
    fun `an empty blob range is empty without a request`() {
        // like registry:2 / S3 storage: a malformed or unsatisfiable range is answered with 416
        route("GET", blobPath(blobDigest)) { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            val match = range?.let { Regex("bytes=(\\d+)-(\\d*)").matchEntire(it) }
            val valid = match != null && match.groupValues[2].let { it.isEmpty() || it.toLong() >= match.groupValues[1].toLong() }
            if (!valid) {
                exchange.respond(416, "", "Content-Range" to "bytes */${blobContent.size}")
            } else {
                val start = match.groupValues[1].toInt()
                val last = match.groupValues[2].toIntOrNull() ?: (blobContent.size - 1)
                exchange.responseHeaders.add("Content-Range", "bytes $start-$last/${blobContent.size}")
                exchange.respond(206, blobContent.copyOfRange(start, last + 1))
            }
        }

        client.blobRange(repository, blobDigest, 5, 0).use { it.readAllBytes() } shouldBe ByteArray(0)
        requests("GET", blobPath(blobDigest)).shouldBeEmpty()
    }

    @Test
    fun `head and missing blobs`() {
        route("HEAD", blobPath(blobDigest)) {
            it.responseHeaders.add("Content-Length", "123")
            it.sendResponseHeaders(200, -1)
        }

        client.headBlob(repository, blobDigest) shouldBe Descriptor("application/octet-stream", blobDigest, 123)
        client.headBlob(repository, manifestDigest).shouldBeNull()
        shouldThrow<NotFoundException> { client.blob(repository, manifestDigest) }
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

        pushed.digest shouldBe Digest.of(content)
        pushed.size shouldBe content.size.toLong()
        pushed.outcome shouldBe PushedBlob.Outcome.UPLOADED
        uploads.blobs[pushed.digest] shouldBe content
        val patch = server.requests.single { it.method == "PATCH" }
        patch.uri.rawQuery shouldBe "_state=s1"
        patch.headers["Content-Range"].shouldBeNull()
        patch.headers["Transfer-Encoding"] shouldBe "chunked"
        val put = server.requests.single { it.method == "PUT" }
        put.uri.rawQuery shouldBe "_state=p300000&digest=sha256%3A${pushed.digest.hex}"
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

        otherBlobs.single() shouldBe content
        other.requests.map { "${it.method} ${it.uri}" }.shouldContainExactly(
            "PATCH /session?token=xyz",
            "PUT /next?token=abc&x=1&digest=sha256%3A${pushed.digest.hex}",
        )
        other.requests.map { it.headers["Authorization"] }.shouldContainOnlyNulls()
    }

    @Test
    fun `chunked upload resumes from the registry's offset after a 416`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val patches = AtomicInteger()
        uploads.onPatch = { id, body ->
            if (patches.incrementAndGet() == 2) {
                // the registry kept only part of the second chunk and rejects it
                uploads.sessions.getValue(id).write(body, 0, 30)
                416
            } else {
                null
            }
        }

        val source = BlobSource.of({ ByteArrayInputStream(content) }, content.size.toLong(), null)
        val pushed = client { chunkSize(300) }.pushBlob(repository, source)

        uploads.blobs[pushed.digest] shouldBe content
        server.requests.filter { it.method == "PATCH" }.map { it.headers["Content-Range"] }
            .shouldContainExactly("0-299", "300-599", "330-629", "630-929", "930-999")
        server.requests.filter { it.method == "GET" && it.path.startsWith("/upload/") } shouldHaveSize 1
    }

    @Test
    fun `chunk by chunk with status and cancel`() {
        Uploads()
        val content = Random.nextBytes(500)

        var session = client.startUpload(repository)
        session.offset.shouldBeZero()
        session.location shouldBe server.uri("/upload/1?_state=s1")
        session = client.uploadChunk(session, RequestBody.Bytes(content.copyOf(200)))
        session.offset shouldBe 200
        client.uploadStatus(session).offset shouldBe 200
        session = client.uploadChunk(session, RequestBody.Bytes(content.copyOfRange(200, 500)))
        client.completeUpload(session, Digest.of(content)) shouldBe Digest.of(content)

        val cancelled = client.startUpload(repository)
        client.cancelUpload(cancelled)
        client.cancelUpload(cancelled)
        shouldThrow<NotFoundException> { client.uploadStatus(cancelled) }
    }

    @Test
    fun `small blobs with known digest are uploaded with POST and PUT`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)

        val pushed = client.pushBlob(repository, BlobSource.of(content))

        pushed.outcome shouldBe PushedBlob.Outcome.UPLOADED
        uploads.blobs[Digest.of(content)] shouldBe content
        server.requests.map { it.method }.shouldContainExactly("GET", "HEAD", "POST", "PUT")
    }

    @Test
    fun `existing blobs are not uploaded`() {
        route("HEAD", blobPath(blobDigest)) {
            it.responseHeaders.add("Content-Length", blobContent.size.toString())
            it.sendResponseHeaders(200, -1)
        }

        val pushed = client.pushBlob(repository, BlobSource.of(blobContent))

        pushed.outcome shouldBe PushedBlob.Outcome.EXISTED
        server.requests.map { it.method } shouldNotContain "POST"
    }

    @Test
    fun `monolithic upload in one POST, or a session if the registry does not support it`() {
        val content = Random.nextBytes(100)
        val digest = Digest.of(content)
        route("POST", "/v2/foo/bar/blobs/uploads/") {
            it.requestBody.readAllBytes() shouldBe content
            it.respond(201, "", "Docker-Content-Digest" to digest.toString())
        }

        client.uploadMonolithic(repository, digest, RequestBody.Bytes(content)).shouldBeNull()
        val post = server.requests.single { it.method == "POST" }
        post.uri.rawQuery shouldBe "digest=sha256%3A${digest.hex}"
        post.headers["Content-Type"] shouldBe "application/octet-stream"

        // registry:2 does not support it and opens a session instead, the body is not sent again
        val uploads = Uploads()
        val session = client.uploadMonolithic(repository, digest, RequestBody.Bytes(content))!!
        server.requests.map { it.method } shouldNotContain "PUT"
        client.completeUpload(session, digest, RequestBody.Bytes(content))
        uploads.blobs[digest] shouldBe content
    }

    @Test
    fun `mounted blobs are not uploaded, a declined mount continues as upload`() {
        val content = Random.nextBytes(100)
        val digest = Digest.of(content)
        val from = RepositoryRef(registry, Repository("other/repo"))
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(201, "", "Docker-Content-Digest" to digest.toString()) }

        client.pushBlob(repository, BlobSource.of(content), from).outcome shouldBe PushedBlob.Outcome.MOUNTED
        server.requests.single { it.method == "POST" }.query.toList()
            .shouldContainExactly("mount" to listOf(digest.toString()), "from" to listOf("other/repo"))

        val uploads = Uploads()
        val mount = client.mountBlob(repository, digest, from)
        mount.isMounted.shouldBeFalse()
        client.cancelUpload(mount.session!!)
        val pushed = client.pushBlob(repository, BlobSource.of(content), from)
        pushed.outcome shouldBe PushedBlob.Outcome.UPLOADED
        uploads.blobs[digest] shouldBe content
        // the upload used the session the declined mount opened
        server.requests.filter { it.method == "POST" } shouldHaveSize 3
        shouldThrow<IllegalArgumentException> {
            client.mountBlob(repository, digest, RepositoryRef(Registry("other.example"), Repository("x")))
        }
    }

    @Test
    fun `a wrong digest cancels the upload`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val wrong = Digest.of(byteArrayOf(1))

        shouldThrow<DigestMismatchException> {
            client.pushBlob(repository, BlobSource.of({ ByteArrayInputStream(content) }, null, wrong))
        } should {
            it.expected shouldBe wrong
            it.actual shouldBe Digest.of(content)
        }
        server.requests.map { it.method }.shouldNotContain("PUT") shouldContain "DELETE"
        uploads.sessions.shouldBeEmpty()
    }

    @Test
    fun `a failed upload cancels the session of the last Location`() {
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202, "", "Location" to "/upload/first", "Range" to "0-0") }
        route("PATCH", "/upload/first") {
            val size = it.requestBody.readAllBytes().size
            it.respond(202, "", "Location" to "/upload/moved?token=abc", "Range" to "0-${size - 1}")
        }
        route("PATCH", "/upload/moved") {
            it.requestBody.readAllBytes()
            it.respond(500)
        }
        route("DELETE", "/upload/first") { it.respond(404) }
        route("DELETE", "/upload/moved") { it.respond(204) }

        // streamed: the digest of the content is not the one declared
        shouldThrow<DigestMismatchException> {
            client.pushBlob(repository, BlobSource.of({ ByteArrayInputStream(Random.nextBytes(1000)) }, null, Digest.of(byteArrayOf(1))))
        }
        requests("DELETE", "/upload/moved").single().uri.rawQuery shouldBe "token=abc"
        requests("DELETE", "/upload/first").shouldBeEmpty()

        // chunked: the second chunk fails
        shouldThrow<UnexpectedStatusException> {
            client { chunkSize(500) }.pushBlob(repository, BlobSource.of({ ByteArrayInputStream(ByteArray(1000)) }, 1000, null))
        }
        requests("DELETE", "/upload/moved") shouldHaveSize 2
        requests("DELETE", "/upload/first").shouldBeEmpty()
    }

    @Test
    fun `a registry reporting another digest is a mismatch`() {
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202, "", "Location" to "/upload") }
        route("PATCH", "/upload") {
            it.requestBody.readAllBytes()
            it.respond(202, "", "Location" to "/upload")
        }
        route("PUT", "/upload") { it.respond(201, "", "Docker-Content-Digest" to manifestDigest.toString()) }

        shouldThrow<DigestMismatchException> {
            client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(blobContent) })
        }.message shouldContain "registry reports"
    }

    @Test
    fun `an upload response without Location fails clearly`() {
        route("POST", "/v2/foo/bar/blobs/uploads/") { it.respond(202) }

        shouldThrow<UnexpectedStatusException> {
            client.startUpload(repository)
        }.message shouldContain "without Location"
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
                null -> exchange.respond(
                    200,
                    index(signature),
                    "Content-Type" to MediaTypes.OCI_INDEX,
                    "Link" to "<$path?page=2>; rel=\"next\"",
                )

                "page=2" -> exchange.respond(200, index(sbom), "Content-Type" to MediaTypes.OCI_INDEX)

                // ignores the filter and does not claim to apply it
                else -> exchange.respond(200, index(signature, sbom), "Content-Type" to MediaTypes.OCI_INDEX)
            }
        }

        client.referrers(repository, manifestDigest).shouldContainExactly(signature, sbom)
        client.referrers(repository, manifestDigest, "application/vnd.example.sbom").shouldContainExactly(sbom)
        requests("GET", path).last().uri.rawQuery shouldBe "artifactType=application%2Fvnd.example.sbom"
        requests("GET", path).first().headers["Accept"] shouldBe MediaTypes.OCI_INDEX
    }

    @Test
    fun `referrers trust OCI-Filters-Applied`() {
        val signature = descriptor("application/vnd.example.signature")
        route("GET", "/v2/foo/bar/referrers/$manifestDigest") {
            // a registry claiming to filter is trusted, even if it lies
            it.respond(200, index(signature), "Content-Type" to MediaTypes.OCI_INDEX, "OCI-Filters-Applied" to "artifactType")
        }

        client.referrers(repository, manifestDigest, "application/vnd.example.sbom").shouldContainExactly(signature)
    }

    @Test
    fun `referrers fall back to the referrers tag`() {
        val signature = descriptor("application/vnd.example.signature")
        val sbom = descriptor("application/vnd.example.sbom")
        val bytes = index(signature, sbom)
        route("GET", manifestPath("sha256-${manifestDigest.hex}")) { it.respond(200, bytes, "Content-Type" to MediaTypes.OCI_INDEX) }

        client.referrers(repository, manifestDigest).shouldContainExactly(signature, sbom)
        client.referrers(repository, manifestDigest, "application/vnd.example.sbom").shouldContainExactly(sbom)
        client.referrers(repository, blobDigest).shouldBeEmpty()
    }

    // ---------------------------------------------------------------------------------------------------- scopes

    @Test
    fun `every operation requests the smallest scope`() {
        val scopes = CopyOnWriteArrayList<List<String>>()
        route("GET", "/token") {
            scopes += it.requestURI.rawQuery.split('&').filter { p -> p.startsWith("scope=") }
                .map { p -> URLDecoder.decode(p.removePrefix("scope="), Charsets.UTF_8) }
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

        scopes.shouldContainExactly(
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
        val basic = "Basic " + Base64.getEncoder().encodeToString("user:secret".encodeToByteArray())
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
        oneRegistry.tags(repository).shouldContainExactly("a")
        shouldThrow<UnauthorizedException> { oneRegistry.tags(otherRepository) }
        server.requests.map { it.headers["Authorization"] } shouldContain basic
        other.requests.shouldNotBeEmpty().forAll { it.headers["Authorization"].shouldBeNull() }

        val everyRegistry = clientWith { credentials(Credentials.Basic("user", "secret")) }
        everyRegistry.tags(otherRepository).shouldContainExactly("a")
        other.requests.map { it.headers["Authorization"] } shouldContain basic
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
        route("POST", "/v2/foo/bar/blobs/uploads/") {
            it.respond(202, "", "Location" to other.uri("/v2/foo/bar/blobs/uploads/x").toString())
        }
        val client = basicAuthRegistry()

        client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(Random.nextBytes(1000)) })

        requests("POST", "/v2/foo/bar/blobs/uploads/").last().headers["Authorization"] shouldStartWith "Basic "
        other.requests.map { it.method }.shouldContainExactly("PATCH", "PUT")
        other.requests.map { it.headers["Authorization"] }.shouldContainOnlyNulls()
    }

    @Test
    fun `credentials are not sent to a Link on another host`() {
        val other = foreignRegistry { it.json(200, """{"name":"foo/bar","tags":["c"]}""") }
        route("GET", "/v2/foo/bar/tags/list") {
            it.json(
                200,
                """{"name":"foo/bar","tags":["a","b"]}""",
                "Link" to "<${other.uri("/v2/foo/bar/tags/list?last=b")}>; rel=\"next\"",
            )
        }
        val client = basicAuthRegistry()

        client.tags(repository).shouldContainExactly("a", "b", "c")
        other.requests.map { it.path }.shouldContainExactly("/v2/foo/bar/tags/list")
        other.requests.map { it.headers["Authorization"] }.shouldContainOnlyNulls()
    }

    // ---------------------------------------------------------------------------------------------- error paths

    @Test
    fun `head by digest fails if the registry reports another digest`() {
        serveManifest(manifestDigest.toString(), digest = blobDigest)

        shouldThrow<DigestMismatchException> { client.headManifest(repository.withDigest(manifestDigest)) } should {
            it.expected shouldBe manifestDigest
            it.actual shouldBe blobDigest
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

        client.headManifest(repository.withTag(Tag("v1"))) shouldBe
            Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifestBytes.size.toLong())
        requests("GET", manifestPath("v1")) shouldHaveSize 1
    }

    @Test
    fun `a blob download to an existing file leaves it alone on failure`(@TempDir dir: Path) {
        val target = Files.writeString(dir.resolve("blob"), "old")
        route("GET", blobPath(blobDigest)) { it.respond(200, blobContent.copyOf().also { c -> c[5]++ }) }

        shouldThrow<NotFoundException> { client.blob(repository, manifestDigest, target) }
        shouldThrow<DigestMismatchException> { client.blob(repository, blobDigest, target) }
        Files.readString(target) shouldBe "old"
        Files.list(dir).use { it.count() } shouldBe 1
    }

    @Test
    fun `closing a blob stream early aborts instead of downloading the rest`() {
        // the wrong digest makes reading the rest fail: closing must not read it
        val wrong = Digest.of(byteArrayOf(1))
        route("GET", blobPath(wrong)) { it.respond(200, blobContent) }

        client.blob(repository, wrong).use { it.read() shouldBe (blobContent[0].toInt() and 0xff) }
        val failure = IllegalStateException("reader failed")
        shouldThrowAny {
            client.blob(repository, wrong) { input ->
                input.readNBytes(10)
                throw failure
            }
        } shouldBeSameInstanceAs failure
        // reading to the end verifies
        shouldThrow<DigestMismatchException> { client.blob(repository, wrong).use { it.readAllBytes() } }
        // a reader stopping early gets the rest verified
        shouldThrow<DigestMismatchException> { client.blob(repository, wrong) { it.readNBytes(10) } }
    }

    @Test
    fun `chunked upload restarts from 0 when the registry lost everything`() {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val patches = AtomicInteger()
        uploads.onPatch = { id, _ ->
            if (patches.incrementAndGet() == 2) {
                // the registry dropped what it had: its status says Range 0-0
                uploads.sessions.getValue(id).reset()
                416
            } else {
                null
            }
        }

        val source = BlobSource.of({ ByteArrayInputStream(content) }, content.size.toLong(), null)
        val pushed = client { chunkSize(300) }.pushBlob(repository, source)

        uploads.blobs[pushed.digest] shouldBe content
        server.requests.filter { it.method == "PATCH" }.map { it.headers["Content-Range"] }
            .shouldContainExactly("0-299", "300-599", "0-299", "300-599", "600-899", "900-999")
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

        shouldThrow<UnexpectedStatusException> {
            client.pushBlob(repository, source)
        }.message shouldContain "makes no progress at offset 0"
        requests("PATCH", "/upload") shouldHaveSize 4
        requests("DELETE", "/upload") shouldHaveSize 1

        confirmed.set(5000)
        shouldThrow<UnexpectedStatusException> {
            client.pushBlob(repository, source)
        }.message shouldContain "registry confirmed 5001 of 1000 bytes"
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

        pushed.digest shouldBe Digest.of(content)
        pushed.size shouldBe content.size.toLong()
        uploads.blobs[pushed.digest] shouldBe content
        server.requests.filter { it.method == "PATCH" } shouldHaveSize 2
    }

    @Test
    fun `a blob the registry rejects as DIGEST_INVALID is a digest mismatch`(@TempDir dir: Path) {
        val uploads = Uploads()
        val content = Random.nextBytes(1000)
        val wrong = Digest.of(byteArrayOf(1))

        shouldThrow<DigestMismatchException> {
            client.pushBlob(repository, BlobSource.of(Files.write(dir.resolve("blob"), content), wrong))
        } should {
            it.expected shouldBe wrong
            it.actual.shouldBeNull()
            it.message shouldContain "DIGEST_INVALID"
        }
        uploads.sessions.shouldBeEmpty()
    }

    @Test
    fun `a source with another size than declared fails`() {
        Uploads()
        val content = Random.nextBytes(1000)

        for (declared in listOf(content.size + 1L, content.size - 1L)) {
            shouldThrow<DigestMismatchException> {
                client.pushBlob(repository, BlobSource.of({ ByteArrayInputStream(content) }, declared, null))
            }.message shouldContain "size mismatch"
        }
        server.requests.map { it.method } shouldNotContain "PUT"
    }

    @Test
    fun `a failing later referrers page fails instead of falling back`() {
        val path = "/v2/foo/bar/referrers/$manifestDigest"
        route("GET", path) { exchange ->
            if (exchange.requestURI.rawQuery == null) {
                exchange.respond(
                    200,
                    index(descriptor(null)),
                    "Content-Type" to MediaTypes.OCI_INDEX,
                    "Link" to "<$path?page=2>; rel=\"next\"",
                )
            } else {
                exchange.json(500, """{"errors":[{"code":"UNKNOWN"}]}""")
            }
        }

        shouldThrow<UnexpectedStatusException> { client.referrers(repository, manifestDigest) }.statusCode shouldBe 500
        server.requests.filter { it.path.contains("/manifests/") }.shouldBeEmpty()
    }

    @Test
    fun `malformed list responses are unexpected statuses`() {
        route("GET", "/v2/foo/bar/tags/list") { it.json(200, "[]") }
        route("GET", "/v2/_catalog") { it.respond(200, ByteArray(16 * 1024 * 1024 + 1) { ' '.code.toByte() }) }

        shouldThrow<UnexpectedStatusException> { client.tags(repository) }.message shouldContain "not a JSON object"
        shouldThrow<UnexpectedStatusException> { client.catalog(registry) }.message shouldContain "list too large"
    }

    @Test
    fun `verifyCredentials checks v2 ping endpoint`() {
        route("GET", "/v2/") { it.respond(200) }
        client.verifyCredentials(registry)

        route("GET", "/v2/") { it.respond(401) }
        shouldThrow<UnauthorizedException> { client.verifyCredentials(registry) }
    }
}
