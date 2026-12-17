@file:JvmName("KircReactor")

package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.MountResult
import de.cmdjulian.kirc.client.Page
import de.cmdjulian.kirc.client.PingResult
import de.cmdjulian.kirc.client.PushedBlob
import de.cmdjulian.kirc.client.PushedManifest
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.client.UploadSession
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.RequestBody
import reactor.core.Disposables
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The [RegistryClient] for Reactor: every blocking method has a twin with the same name and parameters that returns a
 * lazy [Mono] (a [Flux] for the extra `…Pages` methods). Every subscription runs the blocking call on a new virtual
 * thread of this facade (`Mono.fromCallable(…).subscribeOn(scheduler)`, the scheduler from
 * `Schedulers.fromExecutorService` on a virtual-thread-per-task executor). Get it with [RegistryClient.reactive]
 * (`KircReactor.reactive(client)` in Java); [images] gives the high-level operations.
 *
 * - **Threads:** calls never block a Reactor thread (`parallel`, `boundedElastic`) or the subscriber's thread;
 *   signals are emitted on the virtual thread, so `publishOn` a scheduler of your choice for further work.
 *   Callbacks ([BlobReader], progress listeners, sinks, `OutputStream`s) run on the virtual thread and may block.
 * - **Results:** a method without result gives a `Mono<Void>`; one that returns `null` in the blocking client (e.g.
 *   [headManifest] of a missing manifest) completes empty.
 * - **Cancellation:** disposing a subscription interrupts its thread, which aborts the HTTP exchange (the registry
 *   sees the connection closed) and every parallel transfer of the call. What the interrupted call throws is not
 *   signalled.
 * - **Thread locals:** the virtual thread is new for every subscription, so `ThreadLocal`s of the subscriber (e.g. a
 *   logging MDC) and the Reactor `Context` are not visible in callbacks; pass what they need explicitly.
 * - **Streams:** no method returns a raw `InputStream`, so `blob(repository, digest)`, the `blob(repository,
 *   descriptor)` overloads and `blobRange` have no twins: read blobs into a [Path], an [OutputStream] or with a
 *   [BlobReader]. Use [blocking] for the stream variants.
 *
 * Closing it closes the [blocking] client too and disposes the scheduler, which aborts running calls; later
 * subscriptions fail with `IllegalStateException` (also those of [images]). Closing it on one of its own threads (e.g.
 * in `Mono.usingWhen`) does not leave that thread interrupted.
 */
public class ReactiveRegistryClient internal constructor(
    /** The blocking client this facade calls. */
    public val blocking: RegistryClient,
) : AutoCloseable {
    private val threads = VirtualThreadScheduler("kirc-reactor")
    private val images = ReactiveImageOperations(blocking.images(), threads)

    /** See [RegistryClient.maxParallelTransfers]. */
    public val maxParallelTransfers: Int get() = blocking.maxParallelTransfers

    /** The high-level operations, see [RegistryClient.images]; they share this facade's scheduler. */
    public fun images(): ReactiveImageOperations = images

    /** See [RegistryClient.ping]. */
    public fun ping(registry: Registry): Mono<PingResult> = threads.mono { blocking.ping(registry) }

    /** See [RegistryClient.verifyCredentials]. */
    public fun verifyCredentials(registry: Registry): Mono<Void> = threads.void { blocking.verifyCredentials(registry) }

    /** See [RegistryClient.catalogPage]. */
    public fun catalogPage(registry: Registry, pageSize: Int, last: String?): Mono<Page> =
        threads.mono { blocking.catalogPage(registry, pageSize, last) }

    /** See [RegistryClient.catalogPage]. */
    public fun catalogPage(registry: Registry, pageSize: Int): Mono<Page> = threads.mono { blocking.catalogPage(registry, pageSize) }

    /** The pages of the catalog of [registry], each fetched only when requested (see [RegistryClient.catalogPage]). */
    public fun catalogPages(registry: Registry, pageSize: Int): Flux<Page> = pages { last -> catalogPage(registry, pageSize, last) }

    /** See [RegistryClient.catalog]. */
    public fun catalog(registry: Registry): Mono<List<String>> = threads.mono { blocking.catalog(registry) }

    /** See [RegistryClient.tagPage]. */
    public fun tagPage(repository: RepositoryRef, pageSize: Int, last: String?): Mono<Page> =
        threads.mono { blocking.tagPage(repository, pageSize, last) }

    /** See [RegistryClient.tagPage]. */
    public fun tagPage(repository: RepositoryRef, pageSize: Int): Mono<Page> = threads.mono { blocking.tagPage(repository, pageSize) }

    /** The pages of the tags of [repository], each fetched only when requested (see [RegistryClient.tagPage]). */
    public fun tagPages(repository: RepositoryRef, pageSize: Int): Flux<Page> = pages { last -> tagPage(repository, pageSize, last) }

    /** See [RegistryClient.tags]. */
    public fun tags(repository: RepositoryRef): Mono<List<String>> = threads.mono { blocking.tags(repository) }

    /** See [RegistryClient.headManifest]; empty if the manifest does not exist. */
    public fun headManifest(reference: ImageReference): Mono<Descriptor> = threads.mono { blocking.headManifest(reference) }

    /** See [RegistryClient.manifest]. */
    public fun manifest(reference: ImageReference): Mono<ManifestResponse> = threads.mono { blocking.manifest(reference) }

    /** See [RegistryClient.putManifest]. */
    public fun putManifest(reference: ImageReference, bytes: ByteArray, mediaType: String): Mono<PushedManifest> =
        threads.mono { blocking.putManifest(reference, bytes, mediaType) }

    /** See [RegistryClient.putManifest]. */
    public fun putManifest(reference: ImageReference, manifest: ManifestResponse): Mono<PushedManifest> =
        threads.mono { blocking.putManifest(reference, manifest) }

    /** See [RegistryClient.deleteManifest]. */
    public fun deleteManifest(reference: ImageReference): Mono<Void> = threads.void { blocking.deleteManifest(reference) }

    /** See [RegistryClient.deleteTag]. */
    public fun deleteTag(repository: RepositoryRef, tag: Tag): Mono<Void> = threads.void { blocking.deleteTag(repository, tag) }

    /** See [RegistryClient.headBlob]; empty if the blob does not exist. */
    public fun headBlob(repository: RepositoryRef, digest: Digest): Mono<Descriptor> =
        threads.mono { blocking.headBlob(repository, digest) }

    /** Downloads a blob to [target], verified; see [RegistryClient.blob]. */
    public fun blob(repository: RepositoryRef, digest: Digest, target: Path): Mono<Long> =
        threads.mono { blocking.blob(repository, digest, target) }

    /** Writes a blob to [output] on the virtual thread, verified; see [RegistryClient.blob]. */
    public fun blob(repository: RepositoryRef, digest: Digest, output: OutputStream): Mono<Long> =
        threads.mono { blocking.blob(repository, digest, output) }

    /**
     * Calls [reader] on the virtual thread with the verifying stream of a blob; see [RegistryClient.blob]. A `null`
     * result completes empty.
     */
    public fun <T : Any> blob(repository: RepositoryRef, digest: Digest, reader: BlobReader<T>): Mono<T> =
        threads.mono { blocking.blob(repository, digest, reader) }

    /** See [RegistryClient.deleteBlob]. */
    public fun deleteBlob(repository: RepositoryRef, digest: Digest): Mono<Void> = threads.void { blocking.deleteBlob(repository, digest) }

    /** See [RegistryClient.mountBlob]. */
    public fun mountBlob(repository: RepositoryRef, digest: Digest, from: RepositoryRef): Mono<MountResult> =
        threads.mono { blocking.mountBlob(repository, digest, from) }

    /** See [RegistryClient.startUpload]. */
    public fun startUpload(repository: RepositoryRef): Mono<UploadSession> = threads.mono { blocking.startUpload(repository) }

    /** See [RegistryClient.uploadMonolithic]; empty if the registry stored the blob. */
    public fun uploadMonolithic(repository: RepositoryRef, digest: Digest, body: RequestBody): Mono<UploadSession> =
        threads.mono { blocking.uploadMonolithic(repository, digest, body) }

    /** See [RegistryClient.uploadChunk]. */
    public fun uploadChunk(session: UploadSession, body: RequestBody): Mono<UploadSession> =
        threads.mono { blocking.uploadChunk(session, body) }

    /** See [RegistryClient.uploadStream]. */
    public fun uploadStream(session: UploadSession, body: RequestBody): Mono<UploadSession> =
        threads.mono { blocking.uploadStream(session, body) }

    /** See [RegistryClient.completeUpload]. */
    public fun completeUpload(session: UploadSession, digest: Digest): Mono<Digest> =
        threads.mono { blocking.completeUpload(session, digest) }

    /** See [RegistryClient.completeUpload]. */
    public fun completeUpload(session: UploadSession, digest: Digest, body: RequestBody): Mono<Digest> =
        threads.mono { blocking.completeUpload(session, digest, body) }

    /** See [RegistryClient.uploadStatus]. */
    public fun uploadStatus(session: UploadSession): Mono<UploadSession> = threads.mono { blocking.uploadStatus(session) }

    /** See [RegistryClient.cancelUpload]. */
    public fun cancelUpload(session: UploadSession): Mono<Void> = threads.void { blocking.cancelUpload(session) }

    /** See [RegistryClient.pushBlob]. */
    public fun pushBlob(repository: RepositoryRef, source: BlobSource): Mono<PushedBlob> =
        threads.mono { blocking.pushBlob(repository, source) }

    /** See [RegistryClient.pushBlob]. */
    public fun pushBlob(repository: RepositoryRef, source: BlobSource, mountFrom: RepositoryRef?): Mono<PushedBlob> =
        threads.mono { blocking.pushBlob(repository, source, mountFrom) }

    /** See [RegistryClient.referrers]. */
    public fun referrers(repository: RepositoryRef, subject: Digest): Mono<List<Descriptor>> =
        threads.mono { blocking.referrers(repository, subject) }

    /** See [RegistryClient.referrers]. */
    public fun referrers(repository: RepositoryRef, subject: Digest, artifactType: String?): Mono<List<Descriptor>> =
        threads.mono { blocking.referrers(repository, subject, artifactType) }

    /**
     * Disposes this facade's scheduler and closes the [blocking] client; running calls are aborted, later
     * subscriptions fail with `IllegalStateException`.
     */
    override fun close() {
        threads.close()
        blocking.close()
    }

    override fun toString(): String = "ReactiveRegistryClient($blocking)"

    /**
     * The pages from [fetch], strictly on demand: a page is fetched only when the subscriber has requested one more
     * than it got, one at a time (each after the one before, which says where the next one starts).
     *
     * Hand-driven on purpose: `expand` and `concatMap` (even without prefetch) subscribe to the next fetch as soon as
     * the previous page arrives, and a subscribed [fetch] starts its request right away, one page ahead of demand.
     */
    private fun pages(fetch: (last: String?) -> Mono<Page>): Flux<Page> = Flux.create { sink ->
        val seen = HashSet<String>()
        var last: String? = null
        val fetching = AtomicBoolean()
        // replacing the running fetch after the sink was disposed disposes it instead
        val current = Disposables.swap()

        // called on a request and after each page; the flag lets only one of them fetch
        fun next() {
            if (sink.isCancelled || sink.requestedFromDownstream() == 0L || !fetching.compareAndSet(false, true)) return
            val slot = Disposables.swap()
            current.replace(slot)
            @Suppress("CallingSubscribeInNonBlockingScope") // deliberate, see above; nothing here blocks
            slot.update(
                fetch(last).subscribe({ page ->
                    sink.next(page)
                    last = page.last
                    if (last.let { it == null || !seen.add(it) }) {
                        sink.complete()
                    } else {
                        fetching.set(false)
                        next()
                    }
                }, sink::error),
            )
        }
        sink.onRequest { next() }
        sink.onDispose(current)
    }
}

/**
 * The Reactor facade of this client: twins of all its methods returning [Mono]s, run on virtual threads owned by the
 * facade (see [ReactiveRegistryClient]). Each call creates a new facade; closing it closes this client. In Java:
 * `KircReactor.reactive(client)`.
 */
public fun RegistryClient.reactive(): ReactiveRegistryClient = ReactiveRegistryClient(this)
