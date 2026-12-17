package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.auth.AuthChallenge
import de.cmdjulian.kirc.auth.Authorizer
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.auth.Scope
import de.cmdjulian.kirc.image.BlobProgress
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.OciLayout
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.ErrorCode
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpExecutor
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.HttpSettings
import de.cmdjulian.kirc.transport.HttpTransport
import de.cmdjulian.kirc.transport.JdkHttpTransport
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.RegistryHttp
import de.cmdjulian.kirc.transport.RequestBody
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The low-level registry client: the OCI distribution spec 1.1 API, one method per endpoint plus [pushBlob].
 *
 * One client talks to any number of registries; every call names its registry through the [ImageReference],
 * [RepositoryRef] or [Registry] it gets. Authentication (Basic and token, see [Builder.credentials]), endpoint
 * resolution, redirects, retries and timeouts are handled for every call. Every call requests the smallest token scope
 * it needs: `pull` for reads, `pull,push` for uploads and manifest pushes, `delete` for deletes, `registry:catalog:*`
 * for the catalog; a mount additionally requests `pull` on the source repository.
 *
 * Errors are thrown as [KircException]s: a 404 is a [NotFoundException], 401 [UnauthorizedException], 403
 * [DeniedException], every other error status an [de.cmdjulian.kirc.RegistryException] with the OCI error codes of the
 * response. Only methods documented to do so return `null` instead, and only for 404. `InterruptedException` is never
 * wrapped; interrupting a call aborts its HTTP exchange.
 *
 * Blobs are streamed and never held in memory. With a [BlobCache] ([Builder.blobCache]) every blob read goes through it,
 * see there. All calls block; run them on virtual threads for concurrency.
 *
 * Thread-safe. Create it with [builder] or [create] and [close] it when done. It is a final class, not an interface: to
 * test code using it without a registry, give it a fake [HttpTransport] or point it at a mock registry.
 */
public class RegistryClient private constructor(builder: Builder) : AutoCloseable {
    private val ownedTransport: HttpTransport?
    private val executor: HttpExecutor
    private val http: RegistryHttp
    private val closed = AtomicBoolean()

    /** The maximum number of parallel blob transfers of high-level operations. */
    public val maxParallelTransfers: Int = builder.maxParallelTransfers

    private val images = ImageOperations(this)
    private val pager: ListPager
    private val blobPusher = BlobPusher(this, builder.chunkSize)
    private val referrersLister: ReferrersLister
    private val cache: CacheReads? = builder.blobCache?.let { CacheReads(it, closed::get) }

    init {
        val transport = builder.transport
        ownedTransport = if (transport == null) {
            JdkHttpTransport.builder()
                .clients(builder.maxParallelTransfers)
                .connectTimeout(builder.connectTimeout)
                .insecureRegistries(builder.hosts)
                .build()
        } else {
            null
        }
        executor = HttpExecutor(transport ?: ownedTransport!!, builder.settings)
        http = RegistryHttp(executor, Authorizer(executor, builder.credentials), builder.hosts)
        pager = ListPager(http)
        referrersLister = ReferrersLister(this, http)
    }

    /**
     * The high-level operations (resolve, pull, push, copy) on top of this client. They share its connections,
     * credentials and settings, and stop working when it is closed.
     */
    public fun images(): ImageOperations = images

    // ---------------------------------------------------------------------------------------------------- registry

    /**
     * Checks that [registry] serves the distribution API: `GET /v2/` without credentials. A 401 counts as reachable,
     * the result tells the authentication schemes the registry asked for.
     *
     * @throws NetworkException if the registry cannot be reached
     * @throws de.cmdjulian.kirc.RegistryException if `/v2/` answers anything but 200 or 401, e.g. 404 for a server
     *   that is not a registry
     */
    @Throws(InterruptedException::class)
    public fun ping(registry: Registry): PingResult {
        val endpoint = http.endpoint(registry)
        val request = HttpRequest("GET", URI("$endpoint/v2/"))
        val response = executor.execute(request)
        if (response.status != 200 && response.status != 401) throw executor.errorOf(request, response)
        HttpExecutor.discard(response)
        val schemes = AuthChallenge.parse(response.headers.values("WWW-Authenticate")).map { it.scheme }.distinct()
        return PingResult(registry, endpoint, response.status, schemes, response.headers["Docker-Distribution-API-Version"])
    }

    /**
     * Verifies the configured credentials against [registry] by authenticating a `GET /v2/` request (Basic or Bearer
     * token exchange without a repository scope). Succeeds if the registry accepts the credentials.
     *
     * @throws de.cmdjulian.kirc.UnauthorizedException if the credentials are rejected (401)
     * @throws de.cmdjulian.kirc.DeniedException if access is denied (403)
     * @throws NetworkException if the registry cannot be reached
     */
    @Throws(InterruptedException::class)
    public fun verifyCredentials(registry: Registry) {
        val response = http.send(registry, emptySet(), HttpRequest("GET", http.uri(registry, "/v2/")))
        HttpExecutor.discard(response)
    }

    /**
     * One page of the repositories of [registry] (`GET /v2/_catalog?n=&last=`). Many registries restrict or disable
     * the catalog.
     *
     * @param pageSize the maximum number of repositories to return (`n`)
     * @param last the [Page.last] of the previous page, `null` for the first page
     * @throws UnexpectedStatusException if the response is not a JSON object or larger than 16 MiB
     */
    @Throws(InterruptedException::class)
    public fun catalogPage(registry: Registry, pageSize: Int, last: String?): Page {
        require(pageSize > 0) { "pageSize must be positive: $pageSize" }
        return pager.page(registry, CATALOG, "/v2/_catalog" + Protocol.query(mapOf("n" to pageSize, "last" to last)), "repositories")
    }

    /** The first page of the repositories of [registry], see [catalogPage]. */
    @Throws(InterruptedException::class)
    public fun catalogPage(registry: Registry, pageSize: Int): Page = catalogPage(registry, pageSize, null)

    /**
     * All repositories of [registry], following the `Link` headers of the registry's pages.
     *
     * @throws UnexpectedStatusException if a response is not a JSON object or larger than 16 MiB
     */
    @Throws(InterruptedException::class)
    public fun catalog(registry: Registry): List<String> = pager.all(registry, CATALOG, "/v2/_catalog", "repositories")

    /**
     * One page of the tags of [repository] (`GET /v2/<name>/tags/list?n=&last=`).
     *
     * @param pageSize the maximum number of tags to return (`n`)
     * @param last the [Page.last] of the previous page, `null` for the first page
     * @throws NotFoundException if the repository does not exist
     * @throws UnexpectedStatusException if the response is not a JSON object or larger than 16 MiB
     */
    @Throws(InterruptedException::class)
    public fun tagPage(repository: RepositoryRef, pageSize: Int, last: String?): Page {
        require(pageSize > 0) { "pageSize must be positive: $pageSize" }
        val path = "/v2/${repository.path}/tags/list" + Protocol.query(mapOf("n" to pageSize, "last" to last))
        return pager.page(repository.registry, pull(repository), path, "tags")
    }

    /** The first page of the tags of [repository], see [tagPage]. */
    @Throws(InterruptedException::class)
    public fun tagPage(repository: RepositoryRef, pageSize: Int): Page = tagPage(repository, pageSize, null)

    /**
     * All tags of [repository], following the `Link` headers of the registry's pages.
     *
     * @throws NotFoundException if the repository does not exist
     * @throws UnexpectedStatusException if a response is not a JSON object or larger than 16 MiB
     */
    @Throws(InterruptedException::class)
    public fun tags(repository: RepositoryRef): List<String> =
        pager.all(repository.registry, pull(repository), "/v2/${repository.path}/tags/list", "tags")

    // --------------------------------------------------------------------------------------------------- manifests

    /**
     * The descriptor (media type, digest, size) of the manifest [reference] points to, `null` if it does not exist.
     * Sends `HEAD`; if the registry's answer lacks `Docker-Content-Digest`, `Content-Type` or `Content-Length`, the
     * manifest is fetched with [manifest] instead.
     *
     * @throws DigestMismatchException if [reference] has a digest and the registry reports another one
     */
    @Throws(InterruptedException::class)
    public fun headManifest(reference: ImageReference): Descriptor? {
        val repository = reference.repositoryRef
        val request = request("HEAD", repository, "manifests/${reference.manifestReference}", Headers.of("Accept", MANIFEST_ACCEPT))
        val response = http.execute(repository.registry, pull(repository), request)
        if (response.status == 404) {
            HttpExecutor.discard(response)
            return null
        }
        if (response.status !in 200..299) throw executor.errorOf(request, response)
        HttpExecutor.discard(response)
        val digest = response.headers["Docker-Content-Digest"]?.let { Digest.parseOrNull(it.trim()) }
        val mediaType = Protocol.mediaType(response.headers["Content-Type"])
        val size = response.headers["Content-Length"]?.toLongOrNull()
        if (isMismatchedExpectedDigest(digest, reference.digest)) {
            throw DigestMismatchException(reference.digest!!, digest!!)
        }
        if (digest != null && mediaType != null && size != null) return Descriptor(mediaType, reference.digest ?: digest, size)
        return try {
            val manifest = manifest(reference)
            Descriptor(manifest.mediaType, manifest.digest, manifest.size.toLong())
        } catch (_: NotFoundException) {
            null
        }
    }

    private fun isMismatchedExpectedDigest(actual: Digest?, expected: Digest?): Boolean =
        actual != null && expected != null && actual.algorithm == expected.algorithm && actual != expected

    /**
     * Fetches the manifest [reference] points to (by digest if it has one, else by tag), accepting Docker and OCI
     * manifests and indexes. The content is verified against the digest of [reference], or against the registry's
     * `Docker-Content-Digest` when fetched by tag. Manifests larger than [ManifestResponse.MAX_SIZE] are rejected.
     *
     * @throws NotFoundException if the manifest does not exist
     * @throws DigestMismatchException if the content does not match the expected digest
     * @throws InvalidManifestException if the manifest is too large
     */
    @Throws(InterruptedException::class)
    public fun manifest(reference: ImageReference): ManifestResponse {
        val repository = reference.repositoryRef
        val request = request("GET", repository, "manifests/${reference.manifestReference}", Headers.of("Accept", MANIFEST_ACCEPT))
        http.send(repository.registry, pull(repository), request).use { response ->
            val bytes = Protocol.readLimited(response, ManifestResponse.MAX_SIZE) { size ->
                InvalidManifestException("$request: manifest too large: $size bytes, at most ${ManifestResponse.MAX_SIZE} are allowed")
            }
            val contentType = response.headers["Content-Type"]
            val expected = reference.digest ?: response.headers["Docker-Content-Digest"]?.let { Digest.parseOrNull(it.trim()) }
            return if (expected != null) ManifestResponse(bytes, contentType, expected) else ManifestResponse(bytes, contentType)
        }
    }

    /**
     * Pushes the manifest [bytes] exactly as given with `Content-Type` [mediaType]: to the tag of [reference] if it
     * has one, otherwise to its digest. If [reference] has a digest, [bytes] must match it.
     *
     * @throws DigestMismatchException if [bytes] do not match the digest of [reference], or the registry reports
     *   another digest for them
     * @throws InvalidManifestException if [bytes] are larger than [ManifestResponse.MAX_SIZE]
     */
    @Throws(InterruptedException::class)
    public fun putManifest(reference: ImageReference, bytes: ByteArray, mediaType: String): PushedManifest {
        if (bytes.size > ManifestResponse.MAX_SIZE) {
            throw InvalidManifestException("manifest too large: ${bytes.size} bytes, at most ${ManifestResponse.MAX_SIZE} are allowed")
        }
        val expected = reference.digest
        val digest = Digest.of(bytes, expected?.algorithm ?: Digest.Algorithm.SHA256)
        if (expected != null && digest != expected) throw DigestMismatchException(expected, digest)
        val repository = reference.repositoryRef
        val target = reference.tag?.value ?: digest.toString()
        val request =
            request("PUT", repository, "manifests/$target", Headers.of("Content-Type", mediaType), RequestBody.Bytes(bytes, mediaType))
        val response = http.send(repository.registry, push(repository), request)
        HttpExecutor.discard(response)
        verifyRegistryDigest(response, digest)
        val subject = response.headers["OCI-Subject"]?.let { Digest.parseOrNull(it.trim()) }
        return PushedManifest(digest, mediaType, bytes.size.toLong(), subject)
    }

    /** Pushes [manifest] with its original bytes and media type, see [putManifest]. */
    @Throws(InterruptedException::class)
    public fun putManifest(reference: ImageReference, manifest: ManifestResponse): PushedManifest =
        putManifest(reference, manifest.rawBytes, manifest.mediaType)

    /**
     * Deletes the manifest [reference] points to. A tag is resolved to its digest first (like `docker`, registries
     * delete manifests by digest only), so every tag pointing to the manifest goes away.
     *
     * @throws NotFoundException if the manifest does not exist
     * @throws UnexpectedStatusException with status 405 or code `UNSUPPORTED` if the registry does not support or has
     *   disabled deletes
     */
    @Throws(InterruptedException::class)
    public fun deleteManifest(reference: ImageReference) {
        val digest = reference.digest ?: headManifest(reference)?.digest
            ?: throw NotFoundException("manifest $reference not found", 404, emptyList())
        delete(reference.repositoryRef, "manifests/$digest", "manifests")
    }

    /**
     * Deletes only [tag] of [repository] (`DELETE /v2/<name>/manifests/<tag>`, OCI distribution spec 1.1): the manifest
     * and every other tag pointing to it stay. Unlike [deleteManifest] nothing is resolved first.
     *
     * @throws NotFoundException if the tag does not exist
     * @throws UnexpectedStatusException with status 400 or 405, or code `UNSUPPORTED`, if the registry deletes manifests
     *   by digest only (most registries before distribution 1.1) or has deletes disabled
     */
    @Throws(InterruptedException::class)
    public fun deleteTag(repository: RepositoryRef, tag: Tag) {
        delete(repository, "manifests/${tag.value}", "tags")
    }

    // ------------------------------------------------------------------------------------------------------- blobs

    /**
     * The descriptor of blob [digest] in [repository] (media type from `Content-Type`, `application/octet-stream` if
     * absent; size `-1` if the registry did not send `Content-Length`), `null` if it does not exist.
     */
    @Throws(InterruptedException::class)
    public fun headBlob(repository: RepositoryRef, digest: Digest): Descriptor? {
        val request = request("HEAD", repository, "blobs/$digest")
        val response = http.execute(repository.registry, pull(repository), request)
        if (response.status == 404) {
            HttpExecutor.discard(response)
            return null
        }
        if (response.status !in 200..299) throw executor.errorOf(request, response)
        HttpExecutor.discard(response)
        val size = response.headers["Content-Length"]?.toLongOrNull() ?: -1
        return Descriptor(Protocol.mediaType(response.headers["Content-Type"]) ?: BlobSource.OCTET_STREAM, digest, size)
    }

    /**
     * Opens blob [digest] of [repository] as a stream that verifies the content: reading its end throws
     * [DigestMismatchException] if the content does not match [digest] or the announced size. The request is sent
     * now, so errors such as [NotFoundException] are thrown by this call. A broken connection is resumed with a
     * `Range` request transparently.
     *
     * The caller must close the stream. Closing it before the end aborts the download **without verifying** what was
     * read, so a failing `try`-with-resources block does not download the rest of a large blob. To verify content a
     * reader may not consume to the end (tar or gzip decoders often stop early), use the [BlobReader] overload or a
     * sink overload instead.
     *
     * With a [BlobCache] a cached blob is read from there (and verified the same way), a downloaded one is added to
     * it once read to its end; this holds for every `blob` overload.
     *
     * @throws NotFoundException if the blob does not exist in the registry and the [BlobCache] does not hold it (a hit
     *   is not checked against the registry, see [BlobCache])
     * @throws IllegalStateException if the client is closed
     */
    @Throws(InterruptedException::class)
    public fun blob(repository: RepositoryRef, digest: Digest): InputStream = AbortingInputStream(verifyingBlob(repository, digest))

    /**
     * Opens blob [descriptor] of [repository] like [blob], bounded by [Descriptor.size] (when not negative) instead of
     * the registry's `Content-Length`: a `Content-Length` differing from it fails with [DigestMismatchException]
     * before the body is read. The [BlobCache] gets [descriptor] with its media type.
     *
     * @throws NotFoundException if the blob does not exist in the registry and the [BlobCache] does not hold it
     * @throws IllegalStateException if the client is closed
     */
    @Throws(InterruptedException::class)
    public fun blob(repository: RepositoryRef, descriptor: Descriptor): InputStream =
        AbortingInputStream(verifyingBlob(repository, descriptor))

    /**
     * Opens blob [descriptor] of [repository] like [blob], bounded by [Descriptor.size] (when not negative) instead of
     * the registry's `Content-Length`, and reports the read to [listener] as a transfer reports a blob:
     * [ProgressEvent.Kind.STARTED] at the first byte, [ProgressEvent.Kind.PROGRESS] while it is read and
     * [ProgressEvent.Kind.COMPLETED] once it was read to its end and verified (nothing more if the stream is closed
     * before). [ProgressEvent.isCached] tells a blob served by the client's [BlobCache]. The listener runs on the
     * reading thread.
     *
     * @throws NotFoundException if the blob does not exist in the registry and the [BlobCache] does not hold it
     * @throws IllegalStateException if the client is closed
     */
    @Throws(InterruptedException::class)
    public fun blob(repository: RepositoryRef, descriptor: Descriptor, listener: ProgressListener): InputStream {
        val input = verifyingBlob(repository, descriptor)
        val progress = BlobProgress(listener, descriptor)
        return AbortingInputStream(input, progress.track(input)) { progress.finished(ProgressEvent.Kind.COMPLETED) }
    }

    /**
     * Opens [digest] as a verifying stream. A known (non-negative) [expectedSize] from a descriptor bounds the stream
     * and must match the `Content-Length` if the registry sends one, so an untrusted length cannot make the download
     * exceed the descriptor. Without a known size, the `Content-Length` (if any) bounds it. A negative size
     * (descriptors carry `-1` for an unknown size) counts as unknown, so only the digest is verified. The opened GET is
     * closed if the stream cannot be built. With a [BlobCache], a hit is read from there instead (unless [fromCache] is
     * `false`), and a download is copied into it ([mediaType] is what the cache is told the blob is).
     *
     * @throws IllegalStateException if the client is closed
     */
    private fun verifyingBlob(
        repository: RepositoryRef,
        digest: Digest,
        expectedSize: Long? = null,
        mediaType: String = BlobSource.OCTET_STREAM,
        fromCache: Boolean = true,
    ): DigestingInputStream {
        check(!closed.get()) { "client is closed" }
        val known = expectedSize?.takeIf { it >= 0 }
        if (fromCache) cache?.hit(repository, Descriptor(mediaType, digest, known ?: -1))?.let { return it }
        val input = openBlob(repository, digest, 0, null)
        try {
            val announced = input.firstLength?.takeIf { it >= 0 }
            if (known != null && announced != null && announced != known) {
                throw DigestMismatchException(
                    digest,
                    null,
                    "size mismatch for $digest: descriptor states $known bytes, registry announced $announced",
                )
            }
            val size = known ?: announced
            cache?.let { return it.caching(input, repository, Descriptor(mediaType, digest, size ?: -1), size) }
            return if (size != null) DigestingInputStream(input, digest, size) else DigestingInputStream(input, digest)
        } catch (e: Throwable) {
            input.close()
            throw e
        }
    }

    /**
     * Downloads blob [digest] of [repository] to [target], verifying it. The blob is written to a temporary file next
     * to [target] that replaces [target] once the blob is verified, so [target] is left untouched on failure. A
     * symbolic link [target] is kept: the file it points to is replaced. A pipe or device (`/dev/stdout`, `/dev/fd/63`,
     * `/dev/null`) is written directly, as it streams in.
     *
     * @return the size of the blob
     * @throws NotFoundException if the blob does not exist
     * @throws DigestMismatchException if the content does not match [digest]
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun blob(repository: RepositoryRef, digest: Digest, target: Path): Long {
        val input = verifyingBlob(repository, digest)
        var size = 0L
        try {
            // verified inside the write, so a mismatch deletes the temporary file and leaves target untouched
            OciLayout.writeAtomically(target) { output -> size = read(input) { verified -> copy(verified, output) } }
        } catch (e: Throwable) {
            input.abort()
            throw e
        }
        return size
    }

    /**
     * Writes blob [digest] of [repository] to [output], verifying it. [output] is neither flushed nor closed; on
     * a [DigestMismatchException] it has received the wrong content.
     *
     * @return the size of the blob
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun blob(repository: RepositoryRef, digest: Digest, output: OutputStream): Long =
        blob(repository, digest) { input -> copy(input, output) }

    /**
     * Calls [reader] with the verifying stream of blob [digest] of [repository] (see [blob]). After [reader] returns,
     * the rest of the blob is read and the whole blob verified, even if [reader] stopped early. If [reader] throws,
     * the download is aborted without reading the rest.
     *
     * @return what [reader] returned
     * @throws NotFoundException if the blob does not exist
     * @throws DigestMismatchException if the content does not match [digest]
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun <T> blob(repository: RepositoryRef, digest: Digest, reader: BlobReader<T>): T =
        read(verifyingBlob(repository, digest), reader)

    /** Like the [BlobReader] overload of [blob], bounded by the size of [descriptor], whose media type the cache gets. */
    @Throws(IOException::class, InterruptedException::class)
    internal fun <T> readBlob(repository: RepositoryRef, descriptor: Descriptor, reader: BlobReader<T>): T =
        read(verifyingBlob(repository, descriptor), reader)

    /**
     * The first [limit] bytes of blob [descriptor] of [repository], the whole blob verified, for a small blob held in
     * memory (a config). A cached content that does not match is invalidated and the blob downloaded once more, which
     * a streamed read cannot do (its reader has seen the wrong bytes already).
     */
    @Throws(IOException::class, InterruptedException::class)
    internal fun blobBytes(repository: RepositoryRef, descriptor: Descriptor, limit: Int): ByteArray {
        val input = verifyingBlob(repository, descriptor)
        try {
            return read(input) { it.readNBytes(limit) }
        } catch (e: DigestMismatchException) {
            if (!input.fromCache) throw e
            // invalidated by the failed verification, the registry has the real blob
        }
        return read(verifyingBlob(repository, descriptor, fromCache = false)) { it.readNBytes(limit) }
    }

    private fun verifyingBlob(repository: RepositoryRef, descriptor: Descriptor, fromCache: Boolean = true): DigestingInputStream =
        verifyingBlob(repository, descriptor.digest, descriptor.size, descriptor.mediaType, fromCache)

    private fun <T> read(input: DigestingInputStream, reader: BlobReader<T>): T {
        val result = try {
            reader.read(input)
        } catch (e: Throwable) {
            input.abort()
            throw e
        }
        // DigestingInputStream.close reads the rest and verifies it
        input.close()
        return result
    }

    /**
     * Opens the bytes of blob [digest] of [repository] from [offset] to its end with a `Range` request, e.g. to resume
     * a download. The content is **not** verified; the caller verifies the whole blob. Registries that ignore `Range`
     * are handled by skipping. A blob the [BlobCache] holds is read from there, not verified either. The caller must
     * close the stream.
     *
     * @throws NotFoundException if the blob does not exist in the registry and the [BlobCache] does not hold it
     * @throws IllegalStateException if the client is closed
     */
    @Throws(InterruptedException::class)
    public fun blobRange(repository: RepositoryRef, digest: Digest, offset: Long): InputStream = blobRange(repository, digest, offset, null)

    /**
     * Opens [length] bytes (to the end if `null`) of blob [digest] of [repository] from [offset], see [blobRange].
     */
    @Throws(InterruptedException::class)
    public fun blobRange(repository: RepositoryRef, digest: Digest, offset: Long, length: Long?): InputStream =
        blobRange(repository, Descriptor(BlobSource.OCTET_STREAM, digest, -1), offset, length)

    /**
     * Opens [length] bytes (to the end if `null`) of blob [descriptor] of [repository] from [offset], see [blobRange].
     * The [BlobCache] gets [descriptor]: a cached content of another size than [Descriptor.size] (when not negative)
     * is a miss.
     */
    @Throws(InterruptedException::class)
    public fun blobRange(repository: RepositoryRef, descriptor: Descriptor, offset: Long, length: Long?): InputStream {
        require(offset >= 0) { "negative offset: $offset" }
        require(length == null || length >= 0) { "negative length: $length" }
        check(!closed.get()) { "client is closed" }
        if (length == 0L) return InputStream.nullInputStream()
        cache?.range(repository, descriptor, offset, length)?.let { return it }
        val digest = descriptor.digest
        // a length beyond what a Long can address reads to the end, like an HTTP range end beyond the blob size
        return openBlob(repository, digest, offset, length?.takeIf { it <= Long.MAX_VALUE - offset }?.let { offset + it })
    }

    private fun openBlob(repository: RepositoryRef, digest: Digest, start: Long, end: Long?): BlobInputStream {
        val description = "GET ${http.endpoint(repository.registry)}/v2/${repository.path}/blobs/$digest"
        val stream = BlobInputStream(description, start, end, executor.settings.maxAttempts - 1) { offset ->
            val headers = if (offset > 0 || end != null) {
                Headers.of("Range", "bytes=$offset-" + end?.let { (it - 1).toString() }.orEmpty())
            } else {
                Headers.EMPTY
            }
            val request = request("GET", repository, "blobs/$digest", headers)
            val response = http.execute(repository.registry, pull(repository), request)
            when {
                response.status in 200..299 -> response

                // registry:2 and S3 answer a range starting at the end of the blob with 416 and its size: nothing is left
                response.status == 416 && unsatisfiedRangeSize(response.headers["Content-Range"]) == offset -> {
                    HttpExecutor.discard(response)
                    null
                }

                else -> throw executor.errorOf(request, response)
            }
        }
        return stream.connect()
    }

    /**
     * Deletes blob [digest] from [repository].
     *
     * @throws NotFoundException if the blob does not exist
     * @throws UnexpectedStatusException with status 405 or code `UNSUPPORTED` if the registry does not support or has
     *   disabled deletes
     */
    @Throws(InterruptedException::class)
    public fun deleteBlob(repository: RepositoryRef, digest: Digest) {
        delete(repository, "blobs/$digest", "blobs")
    }

    // ----------------------------------------------------------------------------------------------------- uploads

    /**
     * Mounts blob [digest] from repository [from] into [repository] of the same registry
     * (`POST /v2/<name>/blobs/uploads/?mount=<digest>&from=<from>`), requesting `pull` on [from].
     *
     * @return a mounted result (201), or the upload session the registry opened instead (202), which the caller
     *   completes or cancels
     * @throws IllegalArgumentException if the repositories are in different registries
     */
    @Throws(InterruptedException::class)
    public fun mountBlob(repository: RepositoryRef, digest: Digest, from: RepositoryRef): MountResult {
        require(from.registry == repository.registry) { "cannot mount across registries: $from -> $repository" }
        val request = request("POST", repository, "blobs/uploads/" + Protocol.query(mapOf("mount" to digest, "from" to from.path)))
        val scopes = Scope.merge(push(repository) + pull(from))
        val response = http.send(repository.registry, scopes, request)
        HttpExecutor.discard(response)
        if (response.status == 201) return MountResult(digest, null)
        return MountResult(digest, session(repository, request, response, 0))
    }

    /** Starts an upload session in [repository] (`POST /v2/<name>/blobs/uploads/`). */
    @Throws(InterruptedException::class)
    public fun startUpload(repository: RepositoryRef): UploadSession {
        val request = request("POST", repository, "blobs/uploads/")
        val response = http.send(repository.registry, push(repository), request)
        HttpExecutor.discard(response)
        return session(repository, request, response, 0)
    }

    /**
     * Uploads a small blob in one request: `POST /v2/<name>/blobs/uploads/?digest=<digest>` with [body].
     *
     * @return `null` if the registry stored the blob (201); otherwise the registry does not support single-request
     *   uploads (it answers 202, like `registry:2`) and opened an upload session instead, which the caller completes,
     *   e.g. with `completeUpload(session, digest, body)`, or cancels. [RegistryClient.pushBlob] uploads small blobs
     *   with [startUpload] and [completeUpload] directly, which works everywhere with one transfer of the body.
     * @throws DigestMismatchException if the registry reports another digest
     */
    @Throws(InterruptedException::class)
    public fun uploadMonolithic(repository: RepositoryRef, digest: Digest, body: RequestBody): UploadSession? {
        val headers = Headers.of("Content-Type", body.contentType ?: BlobSource.OCTET_STREAM)
        val request = request("POST", repository, "blobs/uploads/" + Protocol.query(mapOf("digest" to digest)), headers, body)
        val response = http.send(repository.registry, push(repository), request)
        HttpExecutor.discard(response)
        if (response.status != 201) return session(repository, request, response, 0)
        verifyRegistryDigest(response, digest)
        return null
    }

    /**
     * Uploads [body] as the next chunk of [session]: `PATCH` with `Content-Range: <offset>-<end>`. The body must have
     * a known length.
     *
     * @return the session to continue with; its offset is the one the registry confirmed. If the registry rejects the
     *   range (416) because it has a different offset, its actual offset is fetched with [uploadStatus] and that
     *   session returned, so the caller resends from [UploadSession.offset].
     */
    @Throws(InterruptedException::class)
    public fun uploadChunk(session: UploadSession, body: RequestBody): UploadSession {
        val length = requireNotNull(body.length) { "a chunk needs a known length" }
        require(length > 0) { "empty chunk" }
        val headers = Headers.builder()
            .set("Content-Type", BlobSource.OCTET_STREAM)
            .set("Content-Range", "${session.offset}-${session.offset + length - 1}")
            .build()
        val request = HttpRequest("PATCH", session.location, headers, body)
        val response = http.execute(session.repository.registry, push(session.repository), request)
        if (response.status == 416) {
            HttpExecutor.discard(response)
            return uploadStatus(session)
        }
        if (response.status !in 200..299) throw executor.errorOf(request, response)
        HttpExecutor.discard(response)
        return session(session.repository, request, response, session.offset + length, previous = session)
    }

    /**
     * Uploads [body] to [session] in one streamed `PATCH` without `Content-Range`; a body without length is sent with
     * chunked transfer encoding.
     *
     * @return the session to complete with [completeUpload]
     */
    @Throws(InterruptedException::class)
    public fun uploadStream(session: UploadSession, body: RequestBody): UploadSession {
        // Without a known length, count what the transport sent (the last stream it opened, after auth retries).
        val counted = AtomicReference<CountingInputStream>()
        val sent = if (body is RequestBody.Stream && body.length == null) {
            RequestBody.Stream(null, { CountingInputStream(body.opener.open()).also(counted::set) }, body.contentType)
        } else {
            body
        }
        val request = HttpRequest("PATCH", session.location, Headers.of("Content-Type", BlobSource.OCTET_STREAM), sent)
        val response = http.send(session.repository.registry, push(session.repository), request)
        HttpExecutor.discard(response)
        val length = body.length ?: counted.get()?.count ?: 0
        return session(session.repository, request, response, session.offset + length, previous = session)
    }

    /**
     * Completes [session]: `PUT <location>&digest=<digest>` (the query of the location is kept) without a body.
     *
     * @return the digest the registry confirmed
     * @throws DigestMismatchException if the registry reports another digest
     */
    @Throws(InterruptedException::class)
    public fun completeUpload(session: UploadSession, digest: Digest): Digest = completeUpload(session, digest, RequestBody.Empty)

    /**
     * Completes [session] like [completeUpload], uploading [body] as the last part of the blob.
     *
     * @throws DigestMismatchException if the registry rejects the content as not matching [digest]
     *   (`DIGEST_INVALID`) or reports another digest
     */
    @Throws(InterruptedException::class)
    public fun completeUpload(session: UploadSession, digest: Digest, body: RequestBody): Digest {
        val uri = Protocol.withQueryParameter(session.location, "digest", digest.toString())
        val headers = if (body is RequestBody.Empty) {
            Headers.EMPTY
        } else {
            Headers.of(
                "Content-Type",
                body.contentType ?: BlobSource.OCTET_STREAM,
            )
        }
        val request = HttpRequest("PUT", uri, headers, body)
        val response = http.execute(session.repository.registry, push(session.repository), request)
        if (response.status !in 200..299) {
            val error = executor.errorOf(request, response)
            if (ErrorCode.BLOB_UPLOAD_UNKNOWN in error.errorCodes && headBlob(session.repository, digest) != null) {
                return digest
            }
            if (ErrorCode.DIGEST_INVALID in error.errorCodes) {
                throw DigestMismatchException(digest, null, "${error.message} (the uploaded content does not match $digest)")
            }
            throw error
        }
        HttpExecutor.discard(response)
        verifyRegistryDigest(response, digest)
        return digest
    }

    /** The current state of [session] (`GET <location>`): its offset as confirmed by the registry. */
    @Throws(InterruptedException::class)
    public fun uploadStatus(session: UploadSession): UploadSession {
        val request = HttpRequest("GET", session.location)
        val response = http.send(session.repository.registry, push(session.repository), request)
        HttpExecutor.discard(response)
        // The registry's answer counts, not the client's (possibly stale) offset: `0-0` here means nothing was stored.
        return session(session.repository, request, response, session.offset, atLeast = 0, previous = session)
    }

    /** Cancels [session] (`DELETE <location>`); a session the registry no longer knows is ignored. */
    @Throws(InterruptedException::class)
    public fun cancelUpload(session: UploadSession) {
        val request = HttpRequest("DELETE", session.location)
        val response = http.execute(session.repository.registry, push(session.repository), request)
        if (response.status != 404 && response.status !in 200..299) throw executor.errorOf(request, response)
        HttpExecutor.discard(response)
    }

    /** See [pushBlob]; without a mount source. */
    @Throws(IOException::class, InterruptedException::class)
    public fun pushBlob(repository: RepositoryRef, source: BlobSource): PushedBlob = pushBlob(repository, source, null)

    /**
     * Pushes a blob like `docker push` does:
     *
     * 1. with a known digest: `HEAD` it, done if the repository has it; with [mountFrom] (another repository of the
     *    same registry that has the blob), try a cross-repository mount
     * 2. small blobs with known digest and size (at most 1 MiB): `POST` + `PUT` with the content
     * 3. with [Builder.chunkSize] set and a known size: chunked `PATCH`es with `Content-Range`, resuming from the
     *    registry's offset after a 416; an unknown digest is computed by reading the source once first
     * 4. otherwise one streamed `PATCH` (chunked transfer encoding if the size is unknown), computing the digest while
     *    streaming, then `PUT ?digest=`
     *
     * The digest the registry reports is verified; a failed upload session is cancelled.
     *
     * @throws DigestMismatchException if the content does not match the digest or size of [source] (detected by the
     *   client while streaming, or reported by the registry as `DIGEST_INVALID`), or the registry reports another
     *   digest
     * @throws IOException if [source] cannot be read
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun pushBlob(repository: RepositoryRef, source: BlobSource, mountFrom: RepositoryRef?): PushedBlob =
        pushBlob(repository, source, mountFrom, null)

    /**
     * [pushBlob], handing an upload session that could not be cancelled because the thread was interrupted to
     * [abandoned] (which may cancel it later from another thread) instead of leaving it to expire.
     */
    internal fun pushBlob(
        repository: RepositoryRef,
        source: BlobSource,
        mountFrom: RepositoryRef?,
        abandoned: ((UploadSession) -> Unit)?,
    ): PushedBlob = blobPusher.push(repository, source, mountFrom, abandoned)

    // --------------------------------------------------------------------------------------------------- referrers

    /** See [referrers]; without an artifact type filter. */
    @Throws(InterruptedException::class)
    public fun referrers(repository: RepositoryRef, subject: Digest): List<Descriptor> = referrers(repository, subject, null)

    /**
     * The manifests in [repository] whose `subject` is [subject] (`GET /v2/<name>/referrers/<digest>`), following
     * `Link` pages, optionally only those of [artifactType] (filtered by the client if the registry does not report the
     * filter in `OCI-Filters-Applied`). Registries without the referrers API (404) are asked for the referrers tag
     * `<algorithm>-<hex>` of the distribution spec's fallback instead; no tag means no referrers.
     */
    @Throws(InterruptedException::class)
    public fun referrers(repository: RepositoryRef, subject: Digest, artifactType: String?): List<Descriptor> =
        referrersLister.list(repository, subject, artifactType)

    // ------------------------------------------------------------------------------------------------------ shared

    private fun uri(repository: RepositoryRef, suffix: String): URI = http.uri(repository.registry, "/v2/${repository.path}/$suffix")

    private fun request(
        method: String,
        repository: RepositoryRef,
        suffix: String,
        headers: Headers = Headers.EMPTY,
        body: RequestBody = RequestBody.Empty,
    ): HttpRequest = HttpRequest(method, uri(repository, suffix), headers, body)

    private fun delete(repository: RepositoryRef, suffix: String, what: String) {
        val request = request("DELETE", repository, suffix)
        val response = http.execute(repository.registry, setOf(Scope.repository(repository.path, "delete")), request, retryPostSend = false)
        if (response.status in 200..299) {
            HttpExecutor.discard(response)
            return
        }
        val error = executor.errorOf(request, response)
        // a registry that deletes manifests by digest only answers a tag delete with 400 (DIGEST_INVALID) or 405
        val unsupportedTag = what == "tags" && error.statusCode == 400
        if (error.statusCode == 405 || ErrorCode.UNSUPPORTED in error.errorCodes || unsupportedTag) {
            throw UnexpectedStatusException(
                "$request: the registry does not support deleting $what or has deletes disabled (${error.statusCode})",
                error.statusCode,
                error.errors,
                error,
            )
        }
        throw error
    }

    /**
     * The upload session of an upload [response]: its `Location` resolved against the request, its offset from the
     * `Range` header, [offset] if there is none. [atLeast] resolves the ambiguous `Range: 0-0` (see
     * [Protocol.uploadOffset]). Without a `Location`, [previous] is continued.
     */
    @Suppress("LongParameterList") // the exchange that answered, and where the upload stands; two have defaults
    private fun session(
        repository: RepositoryRef,
        request: HttpRequest,
        response: HttpResponse,
        offset: Long,
        atLeast: Long = offset,
        previous: UploadSession? = null,
    ): UploadSession {
        val location = response.headers["Location"]?.let { Protocol.resolve(request.uri, it) }
            ?: previous?.location
            ?: throw UnexpectedStatusException("$request: ${response.status} without Location header", response.status)
        return UploadSession(repository, location, Protocol.uploadOffset(response.headers["Range"], atLeast) ?: offset)
    }

    private fun verifyRegistryDigest(response: HttpResponse, digest: Digest) {
        val reported = response.headers["Docker-Content-Digest"]?.let { Digest.parseOrNull(it.trim()) } ?: return
        if (reported.algorithm == digest.algorithm && reported != digest) {
            throw DigestMismatchException(digest, reported, "registry reports digest $reported, expected $digest")
        }
    }

    private fun copy(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(Digest.BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return total
            output.write(buffer, 0, read)
            total += read
        }
    }

    /**
     * Closes the HTTP machinery and, if the client created it, the transport. Running calls are aborted, also with a
     * caller-supplied transport: waits for responses, pauses before retries and response body reads in progress fail
     * with `IllegalStateException`.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        executor.close()
        ownedTransport?.close()
    }

    override fun toString(): String = "RegistryClient"

    /**
     * Configures a [RegistryClient]. Not thread-safe.
     */
    public class Builder internal constructor() {
        internal var transport: HttpTransport? = null
        internal var credentials: CredentialProvider = CredentialProvider.anonymous()
        internal var hosts: RegistryHosts = RegistryHosts.DEFAULT
        internal var settings: HttpSettings = HttpSettings()
        internal var connectTimeout: Duration? = Duration.ofSeconds(30)
        internal var maxParallelTransfers: Int = DEFAULT_PARALLEL_TRANSFERS
        internal var chunkSize: Long? = null
        internal var blobCache: BlobCache? = null

        /**
         * The transport to use instead of a [JdkHttpTransport] created (and closed) by the client. The client does
         * not close it, and [connectTimeout] and the TLS settings of insecure registries are up to it.
         */
        public fun transport(transport: HttpTransport): Builder = apply { this.transport = transport }

        /**
         * Where credentials come from; anonymous by default. Each `credentials` / [dockerCredentials] call replaces the
         * source set before; combine several with [CredentialProvider.chain] and [CredentialProvider.of].
         */
        public fun credentials(provider: CredentialProvider): Builder = apply { credentials = provider }

        /** The same [credentials] for every registry. */
        public fun credentials(credentials: Credentials): Builder = credentials(CredentialProvider.of(credentials))

        /** [credentials] for [registry] (e.g. `ghcr.io`), anonymous for all others. */
        public fun credentials(registry: String, credentials: Credentials): Builder =
            credentials(CredentialProvider.of(registry, credentials))

        /**
         * Credentials like the Docker CLI finds them: `DOCKER_AUTH_CONFIG`, `config.json` and credential helpers, see
         * [de.cmdjulian.kirc.docker.DockerConfigCredentialProvider].
         */
        public fun dockerCredentials(): Builder = credentials(CredentialProvider.dockerConfig())

        /**
         * Endpoints, insecure registries and mirrors (endpoint overrides), see [RegistryHosts]; by default only
         * loopback registries are insecure. Insecure registries also skip TLS verification on the default transport.
         */
        public fun registryHosts(hosts: RegistryHosts): Builder = apply { this.hosts = hosts }

        /**
         * The `User-Agent` header; default `kirc/<version>`.
         *
         * @throws IllegalArgumentException if [userAgent] has characters no header can carry (control characters,
         *   characters above `0xFF`)
         */
        public fun userAgent(userAgent: String): Builder = apply { settings = settings.copy(userAgent = userAgent) }

        /**
         * Attempts per HTTP exchange including the first one (default 3); 1 disables retries. Network errors, 429
         * and 502/503/504 are retried for idempotent requests, with backoff and `Retry-After`. Also bounds how often a
         * broken blob download is resumed.
         */
        public fun maxAttempts(attempts: Int): Builder = apply { settings = settings.copy(maxAttempts = attempts) }

        /** The connect timeout of the default transport (default 30 s); `null` or `ChronoUnit.FOREVER` waits forever. */
        public fun connectTimeout(timeout: Duration?): Builder = apply { connectTimeout = timeout }

        /**
         * How long a response body read may block before the connection is closed (default 60 s); `null` disables
         * it.
         */
        public fun idleTimeout(timeout: Duration?): Builder = apply { settings = settings.copy(idleTimeout = timeout) }

        /**
         * How long to wait for response headers after the request body made progress (default 5 min); `null`
         * disables it. Registries may take a while to commit large uploads.
         */
        public fun responseTimeout(timeout: Duration?): Builder = apply { settings = settings.copy(responseTimeout = timeout) }

        /**
         * The maximum number of parallel blob transfers of each high-level operation (default 5); also the size of the
         * default transport's client pool. The cap is per operation: concurrent operations each run their own transfers.
         */
        public fun maxParallelTransfers(transfers: Int): Builder = apply {
            require(transfers >= 1) { "maxParallelTransfers must be at least 1" }
            maxParallelTransfers = transfers
        }

        /**
         * Uploads blobs of known size in chunks of [bytes] (`PATCH` with `Content-Range`) instead of one streamed
         * request, e.g. for registries behind proxies that limit request sizes; `null` (default) streams.
         */
        public fun chunkSize(bytes: Long?): Builder = apply {
            require(bytes == null || bytes > 0) { "chunk size must be positive" }
            chunkSize = bytes
        }

        /**
         * Reads every blob through [cache] (`null`, the default: none): hits are not downloaded, downloads are added to
         * it once verified. Manifests are never cached. See [BlobCache].
         */
        public fun blobCache(cache: BlobCache?): Builder = apply { blobCache = cache }

        /** Creates the client. */
        public fun build(): RegistryClient = RegistryClient(this)
    }

    public companion object {
        /** The `Accept` header for manifests, in Docker's (containerd's) order. */
        internal val MANIFEST_ACCEPT: String = listOf(
            MediaTypes.DOCKER_MANIFEST,
            MediaTypes.DOCKER_MANIFEST_LIST,
            MediaTypes.OCI_MANIFEST,
            MediaTypes.OCI_INDEX,
        ).joinToString(", ")

        private const val DEFAULT_PARALLEL_TRANSFERS = 5
        private val CATALOG = setOf(Scope.CATALOG)

        private fun pull(repository: RepositoryRef) = setOf(Scope.pull(repository.path))

        private fun push(repository: RepositoryRef) = setOf(Scope.push(repository.path))

        /** A new builder. */
        @JvmStatic
        public fun builder(): Builder = Builder()

        /** A client with the defaults: anonymous, [JdkHttpTransport], [RegistryHosts.DEFAULT]. */
        @JvmStatic
        public fun create(): RegistryClient = Builder().build()
    }
}

/** The repository path of [RepositoryRef], as the distribution API puts it into URLs, e.g. `library/busybox`. */
internal val RepositoryRef.path: String get() = repository.path
