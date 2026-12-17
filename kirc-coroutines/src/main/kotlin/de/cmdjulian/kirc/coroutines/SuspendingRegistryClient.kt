package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.MountResult
import de.cmdjulian.kirc.client.Page
import de.cmdjulian.kirc.client.PingResult
import de.cmdjulian.kirc.client.PushedBlob
import de.cmdjulian.kirc.client.PushedManifest
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.client.UploadSession
import de.cmdjulian.kirc.kotlin.RegistryClientDsl
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.RequestBody
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.OutputStream
import java.nio.file.Path

/**
 * The [RegistryClient] for coroutines: every blocking method has a `suspend` twin with the same name and parameters
 * that runs the blocking call on a virtual thread of this facade and suspends until it returns. Get it with
 * [RegistryClient.suspending] or create it with the configuration DSL ([SuspendingRegistryClient.Companion.invoke]);
 * [images] gives the high-level operations.
 *
 * - **Threads:** calls never run on `Dispatchers.IO`, `Default` or the caller's thread, but each on a new virtual
 *   thread of an executor this facade owns; callbacks ([BlobReader], [de.cmdjulian.kirc.image.ImageSink],
 *   `OutputStream`s, `RequestBody` openers) run there too and may block. Only the `progress` lambdas of
 *   [SuspendingImageOperations] run in the caller's coroutine context.
 * - **Cancellation:** cancelling the calling coroutine interrupts that thread, which aborts the HTTP exchange (the
 *   registry sees the connection closed) and every parallel transfer of the call; the call throws
 *   `CancellationException`.
 * - **Thread locals:** the virtual thread is new for every call, so `ThreadLocal`s of the caller (e.g. a logging MDC)
 *   are not visible in callbacks; pass what they need explicitly. The coroutine context is not propagated either.
 * - **Streams:** no method returns a raw `InputStream` (reading it would block the coroutine's thread), so
 *   `blob(repository, digest)`, the `blob(repository, descriptor)` overloads and `blobRange` have no twins here: read
 *   blobs into a [Path], an [OutputStream] or with a [BlobReader] that runs on the virtual thread. Use [blocking] for
 *   the stream variants.
 *
 * Closing it closes the [blocking] client too, which aborts running calls; later calls throw
 * `IllegalStateException` (also those of [images]).
 */
public class SuspendingRegistryClient internal constructor(
    /** The blocking client this facade calls. */
    public val blocking: RegistryClient,
) : AutoCloseable {
    private val threads = VirtualThreads("kirc-coroutines")
    private val images = SuspendingImageOperations(blocking.images(), threads)

    /** See [RegistryClient.maxParallelTransfers]. */
    public val maxParallelTransfers: Int get() = blocking.maxParallelTransfers

    /** The high-level operations, see [RegistryClient.images]; they share this facade's threads. */
    public fun images(): SuspendingImageOperations = images

    /** See [RegistryClient.ping]. */
    public suspend fun ping(registry: Registry): PingResult = threads.onVirtualThread { blocking.ping(registry) }

    /** See [RegistryClient.verifyCredentials]. */
    public suspend fun verifyCredentials(registry: Registry): Unit = threads.onVirtualThread { blocking.verifyCredentials(registry) }

    /** See [RegistryClient.catalogPage]. */
    public suspend fun catalogPage(registry: Registry, pageSize: Int, last: String?): Page =
        threads.onVirtualThread { blocking.catalogPage(registry, pageSize, last) }

    /** See [RegistryClient.catalogPage]. */
    public suspend fun catalogPage(registry: Registry, pageSize: Int): Page =
        threads.onVirtualThread { blocking.catalogPage(registry, pageSize) }

    /**
     * The pages of the catalog of [registry], each fetched when the flow asks for it (see [RegistryClient.catalogPage]).
     */
    public fun catalogPages(registry: Registry, pageSize: Int): Flow<Page> = pages { last -> catalogPage(registry, pageSize, last) }

    /** See [RegistryClient.catalog]. */
    public suspend fun catalog(registry: Registry): List<String> = threads.onVirtualThread { blocking.catalog(registry) }

    /** See [RegistryClient.tagPage]. */
    public suspend fun tagPage(repository: RepositoryRef, pageSize: Int, last: String?): Page =
        threads.onVirtualThread { blocking.tagPage(repository, pageSize, last) }

    /** See [RegistryClient.tagPage]. */
    public suspend fun tagPage(repository: RepositoryRef, pageSize: Int): Page =
        threads.onVirtualThread { blocking.tagPage(repository, pageSize) }

    /** The pages of the tags of [repository], each fetched when the flow asks for it (see [RegistryClient.tagPage]). */
    public fun tagPages(repository: RepositoryRef, pageSize: Int): Flow<Page> = pages { last -> tagPage(repository, pageSize, last) }

    /** See [RegistryClient.tags]. */
    public suspend fun tags(repository: RepositoryRef): List<String> = threads.onVirtualThread { blocking.tags(repository) }

    /** See [RegistryClient.headManifest]. */
    public suspend fun headManifest(reference: ImageReference): Descriptor? = threads.onVirtualThread { blocking.headManifest(reference) }

    /** See [RegistryClient.manifest]. */
    public suspend fun manifest(reference: ImageReference): ManifestResponse = threads.onVirtualThread { blocking.manifest(reference) }

    /** See [RegistryClient.putManifest]. */
    public suspend fun putManifest(reference: ImageReference, bytes: ByteArray, mediaType: String): PushedManifest =
        threads.onVirtualThread { blocking.putManifest(reference, bytes, mediaType) }

    /** See [RegistryClient.putManifest]. */
    public suspend fun putManifest(reference: ImageReference, manifest: ManifestResponse): PushedManifest =
        threads.onVirtualThread { blocking.putManifest(reference, manifest) }

    /** See [RegistryClient.deleteManifest]. */
    public suspend fun deleteManifest(reference: ImageReference): Unit = threads.onVirtualThread { blocking.deleteManifest(reference) }

    /** See [RegistryClient.deleteTag]. */
    public suspend fun deleteTag(repository: RepositoryRef, tag: Tag): Unit =
        threads.onVirtualThread { blocking.deleteTag(repository, tag) }

    /** See [RegistryClient.headBlob]. */
    public suspend fun headBlob(repository: RepositoryRef, digest: Digest): Descriptor? =
        threads.onVirtualThread { blocking.headBlob(repository, digest) }

    /** Downloads a blob to [target], verified; see [RegistryClient.blob]. */
    public suspend fun blob(repository: RepositoryRef, digest: Digest, target: Path): Long =
        threads.onVirtualThread { blocking.blob(repository, digest, target) }

    /** Writes a blob to [output] on the virtual thread, verified; see [RegistryClient.blob]. */
    public suspend fun blob(repository: RepositoryRef, digest: Digest, output: OutputStream): Long =
        threads.onVirtualThread { blocking.blob(repository, digest, output) }

    /** Calls [reader] on the virtual thread with the verifying stream of a blob; see [RegistryClient.blob]. */
    public suspend fun <T> blob(repository: RepositoryRef, digest: Digest, reader: BlobReader<T>): T =
        threads.onVirtualThread { blocking.blob(repository, digest, reader) }

    /** See [RegistryClient.deleteBlob]. */
    public suspend fun deleteBlob(repository: RepositoryRef, digest: Digest): Unit =
        threads.onVirtualThread { blocking.deleteBlob(repository, digest) }

    /** See [RegistryClient.mountBlob]. */
    public suspend fun mountBlob(repository: RepositoryRef, digest: Digest, from: RepositoryRef): MountResult =
        threads.onVirtualThread { blocking.mountBlob(repository, digest, from) }

    /** See [RegistryClient.startUpload]. */
    public suspend fun startUpload(repository: RepositoryRef): UploadSession = threads.onVirtualThread { blocking.startUpload(repository) }

    /** See [RegistryClient.uploadMonolithic]. */
    public suspend fun uploadMonolithic(repository: RepositoryRef, digest: Digest, body: RequestBody): UploadSession? =
        threads.onVirtualThread { blocking.uploadMonolithic(repository, digest, body) }

    /** See [RegistryClient.uploadChunk]. */
    public suspend fun uploadChunk(session: UploadSession, body: RequestBody): UploadSession =
        threads.onVirtualThread { blocking.uploadChunk(session, body) }

    /** See [RegistryClient.uploadStream]. */
    public suspend fun uploadStream(session: UploadSession, body: RequestBody): UploadSession =
        threads.onVirtualThread { blocking.uploadStream(session, body) }

    /** See [RegistryClient.completeUpload]. */
    public suspend fun completeUpload(session: UploadSession, digest: Digest): Digest =
        threads.onVirtualThread { blocking.completeUpload(session, digest) }

    /** See [RegistryClient.completeUpload]. */
    public suspend fun completeUpload(session: UploadSession, digest: Digest, body: RequestBody): Digest =
        threads.onVirtualThread { blocking.completeUpload(session, digest, body) }

    /** See [RegistryClient.uploadStatus]. */
    public suspend fun uploadStatus(session: UploadSession): UploadSession = threads.onVirtualThread { blocking.uploadStatus(session) }

    /** See [RegistryClient.cancelUpload]. */
    public suspend fun cancelUpload(session: UploadSession): Unit = threads.onVirtualThread { blocking.cancelUpload(session) }

    /** See [RegistryClient.pushBlob]. */
    public suspend fun pushBlob(repository: RepositoryRef, source: BlobSource): PushedBlob =
        threads.onVirtualThread { blocking.pushBlob(repository, source) }

    /** See [RegistryClient.pushBlob]. */
    public suspend fun pushBlob(repository: RepositoryRef, source: BlobSource, mountFrom: RepositoryRef?): PushedBlob =
        threads.onVirtualThread { blocking.pushBlob(repository, source, mountFrom) }

    /** See [RegistryClient.referrers]. */
    public suspend fun referrers(repository: RepositoryRef, subject: Digest): List<Descriptor> =
        threads.onVirtualThread { blocking.referrers(repository, subject) }

    /** See [RegistryClient.referrers]. */
    public suspend fun referrers(repository: RepositoryRef, subject: Digest, artifactType: String?): List<Descriptor> =
        threads.onVirtualThread { blocking.referrers(repository, subject, artifactType) }

    /** Closes this facade's threads and the [blocking] client; running calls are aborted, later ones throw `IllegalStateException`. */
    override fun close() {
        threads.close()
        blocking.close()
    }

    override fun toString(): String = "SuspendingRegistryClient($blocking)"

    public companion object {
        /**
         * Creates a [RegistryClient] configured by [block] (the DSL of [de.cmdjulian.kirc.kotlin.invoke]) and returns
         * its coroutine facade; closing the facade closes the client.
         *
         * ```kotlin
         * val client = SuspendingRegistryClient {
         *     credentials { dockerConfig() }
         *     transfers { maxParallel = 8 }
         * }
         * ```
         */
        public operator fun invoke(block: RegistryClientDsl.() -> Unit): SuspendingRegistryClient = RegistryClient(block).suspending()
    }

    private fun pages(fetch: suspend (last: String?) -> Page): Flow<Page> = flow {
        val seen = HashSet<String>()
        var last: String? = null
        do {
            val page = fetch(last)
            emit(page)
            last = page.last
        } while (last != null && seen.add(last))
    }
}

/**
 * The coroutine facade of this client: suspend twins of all its methods, run on virtual threads owned by the facade
 * (see [SuspendingRegistryClient]). Each call creates a new facade; closing it closes this client.
 */
public fun RegistryClient.suspending(): SuspendingRegistryClient = SuspendingRegistryClient(this)
