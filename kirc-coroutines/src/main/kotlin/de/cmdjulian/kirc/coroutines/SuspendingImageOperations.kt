package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.kotlin.copy
import de.cmdjulian.kirc.kotlin.export
import de.cmdjulian.kirc.kotlin.pull
import de.cmdjulian.kirc.kotlin.push
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.OutputStream
import java.nio.file.Path

/**
 * The [ImageOperations] for coroutines, run on the virtual threads of the [SuspendingRegistryClient] it came from
 * ([SuspendingRegistryClient.images]): a `suspend` twin of every method. The transfers (pull, push, copy, export) take
 * their options as named arguments with defaults (`null` keeps the core's default) instead of varargs, and their
 * progress as a trailing suspending lambda:
 *
 * ```kotlin
 * images.pull("alpine:3.20", Path("layout"), platforms = PlatformFilter.all()) { event -> println(event) }
 * ```
 *
 * **Progress:** the `progress` lambda runs in the caller's coroutine context (its dispatcher), one event at a time, so
 * it need not be thread-safe. The transfer threads never wait for it: while it is busy, a newer
 * [ProgressEvent.Kind.PROGRESS] of a blob replaces the one still waiting, [ProgressEvent.Kind.STARTED] and the final
 * events are always delivered, in order per blob. The call returns after the transfer finished and every event was
 * delivered. If the lambda throws, the transfer is cancelled and the exception is thrown by the call. Without a lambda
 * there is no such bridge.
 *
 * Threads, cancellation and thread locals behave as described at [SuspendingRegistryClient]: cancelling a pull, push,
 * copy or export interrupts its transfers and aborts their HTTP exchanges; a cancelled export to a [Path] leaves no
 * file, one to an [OutputStream] leaves it incomplete. Sinks and sources run on virtual threads and may block.
 */
public class SuspendingImageOperations internal constructor(
    /** The blocking operations this facade calls. */
    public val blocking: ImageOperations,
    private val threads: VirtualThreads,
) {
    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: ImageReference): ResolvedImage = threads.onVirtualThread { blocking.resolve(reference) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: String): ResolvedImage = threads.onVirtualThread { blocking.resolve(reference) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: ImageReference, platform: Platform): ResolvedImage =
        threads.onVirtualThread { blocking.resolve(reference, platform) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: ImageReference, matcher: PlatformMatcher): ResolvedImage =
        threads.onVirtualThread { blocking.resolve(reference, matcher) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: String, platform: Platform): ResolvedImage =
        threads.onVirtualThread { blocking.resolve(reference, platform) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: String, matcher: PlatformMatcher): ResolvedImage =
        threads.onVirtualThread { blocking.resolve(reference, matcher) }

    /** See [ImageOperations.resolveAll]. */
    public suspend fun resolveAll(reference: ImageReference): List<ResolvedImage> =
        threads.onVirtualThread { blocking.resolveAll(reference) }

    /** See [ImageOperations.resolveAll]. */
    public suspend fun resolveAll(reference: String): List<ResolvedImage> = threads.onVirtualThread { blocking.resolveAll(reference) }

    /** See [ImageOperations.exists]. */
    public suspend fun exists(reference: ImageReference): Boolean = threads.onVirtualThread { blocking.exists(reference) }

    /** See [ImageOperations.exists]. */
    public suspend fun exists(reference: String): Boolean = threads.onVirtualThread { blocking.exists(reference) }

    /** See [ImageOperations.manifestDigest]. */
    public suspend fun manifestDigest(reference: ImageReference): Digest = threads.onVirtualThread { blocking.manifestDigest(reference) }

    /** See [ImageOperations.manifestDigest]. */
    public suspend fun manifestDigest(reference: String): Digest = threads.onVirtualThread { blocking.manifestDigest(reference) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: ImageReference): ConfigResponse = threads.onVirtualThread { blocking.config(reference) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: String): ConfigResponse = threads.onVirtualThread { blocking.config(reference) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: ImageReference, platform: Platform): ConfigResponse =
        threads.onVirtualThread { blocking.config(reference, platform) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: String, platform: Platform): ConfigResponse =
        threads.onVirtualThread { blocking.config(reference, platform) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: ImageReference, matcher: PlatformMatcher): ConfigResponse =
        threads.onVirtualThread { blocking.config(reference, matcher) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: String, matcher: PlatformMatcher): ConfigResponse =
        threads.onVirtualThread { blocking.config(reference, matcher) }

    /** See [ImageOperations.deleteManifest]. */
    public suspend fun deleteManifest(reference: ImageReference): Unit = threads.onVirtualThread { blocking.deleteManifest(reference) }

    /** See [ImageOperations.deleteManifest]. */
    public suspend fun deleteManifest(reference: String): Unit = threads.onVirtualThread { blocking.deleteManifest(reference) }

    /**
     * Pulls [reference] into the OCI image layout directory [target], see [ImageOperations.pull].
     *
     * @param platforms which platforms to pull; `null` for this machine's, like `docker pull`
     * @param parallelism how many blobs are downloaded at once; `null` for the default (3)
     * @param progress receives the progress of every blob in the caller's coroutine context, see
     *   [SuspendingImageOperations]
     */
    public suspend fun pull(
        reference: ImageReference,
        target: Path,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.pull(
            reference,
            target,
            platforms = platforms,
            parallelism = parallelism,
            progress = it,
        )
    }

    /** See [pull]; [reference] is parsed with [ImageReference.parse]. */
    public suspend fun pull(
        reference: String,
        target: Path,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.pull(
            reference,
            target,
            platforms = platforms,
            parallelism = parallelism,
            progress = it,
        )
    }

    /** Pulls [reference] into [sink] (called on virtual threads), see [ImageOperations.pull] and the overload with a [Path]. */
    public suspend fun pull(
        reference: ImageReference,
        sink: ImageSink,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.pull(
            reference,
            sink,
            platforms = platforms,
            parallelism = parallelism,
            progress = it,
        )
    }

    /** See [pull]; [reference] is parsed with [ImageReference.parse]. */
    public suspend fun pull(
        reference: String,
        sink: ImageSink,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.pull(
            reference,
            sink,
            platforms = platforms,
            parallelism = parallelism,
            progress = it,
        )
    }

    /**
     * Pushes the image archive file or OCI layout directory [source] to [reference], see [ImageOperations.push].
     *
     * @param platforms which platforms of the source to push; `null` for all
     * @param parallelism how many blobs are uploaded at once; `null` for
     *   [de.cmdjulian.kirc.client.RegistryClient.maxParallelTransfers]
     * @param layerCompression how uncompressed layers of an image archive are compressed while they are pushed; `null`
     *   for [Compression.GZIP], see [de.cmdjulian.kirc.image.PushOption]
     * @param mountFrom a repository of the target registry to mount blobs from instead of uploading them, see
     *   [de.cmdjulian.kirc.image.PushOption.mountFrom]; for a name use [RepositoryRef.parse], e.g.
     *   `mountFrom = RepositoryRef.parse("registry.example.com/team/base")` (it takes no `String`, so that
     *   the push overloads stay unambiguous)
     * @param progress receives the progress of every blob in the caller's coroutine context, see
     *   [SuspendingImageOperations]
     */
    public suspend fun push(
        reference: ImageReference,
        source: Path,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        layerCompression: Compression? = null,
        mountFrom: RepositoryRef? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.push(
            reference,
            source,
            platforms = platforms,
            parallelism = parallelism,
            layerCompression = layerCompression,
            mountFrom = mountFrom,
            progress = it,
        )
    }

    /** See [push]; [reference] is parsed with [ImageReference.parse]. */
    public suspend fun push(
        reference: String,
        source: Path,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        layerCompression: Compression? = null,
        mountFrom: RepositoryRef? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.push(
            reference,
            source,
            platforms = platforms,
            parallelism = parallelism,
            layerCompression = layerCompression,
            mountFrom = mountFrom,
            progress = it,
        )
    }

    /**
     * Pushes the image archive file or OCI layout directory [source] to the reference it was saved as, see
     * [ImageOperations.push] and the overload with a reference for the arguments.
     */
    public suspend fun push(
        source: Path,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        layerCompression: Compression? = null,
        mountFrom: RepositoryRef? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.push(
            source,
            platforms = platforms,
            parallelism = parallelism,
            layerCompression = layerCompression,
            mountFrom = mountFrom,
            progress = it,
        )
    }

    /** Pushes [source] (read on virtual threads) to [reference], see [ImageOperations.push] and the overload with a [Path]. */
    public suspend fun push(
        reference: ImageReference,
        source: ImageSource,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        layerCompression: Compression? = null,
        mountFrom: RepositoryRef? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.push(
            reference,
            source,
            platforms = platforms,
            parallelism = parallelism,
            layerCompression = layerCompression,
            mountFrom = mountFrom,
            progress = it,
        )
    }

    /** See [push]; [reference] is parsed with [ImageReference.parse]. */
    public suspend fun push(
        reference: String,
        source: ImageSource,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        layerCompression: Compression? = null,
        mountFrom: RepositoryRef? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.push(
            reference,
            source,
            platforms = platforms,
            parallelism = parallelism,
            layerCompression = layerCompression,
            mountFrom = mountFrom,
            progress = it,
        )
    }

    /**
     * Exports [reference] into the image archive file [target], see [ImageOperations.export].
     *
     * @param format the layout of the archive; `null` for [ArchiveFormat.DOCKER_25]
     * @param compression the compression of the whole archive; `null` for [Compression.NONE]
     * @param platforms which platforms to export; `null` for this machine's
     * @param progress receives the progress of every blob in the caller's coroutine context, see
     *   [SuspendingImageOperations]
     */
    public suspend fun export(
        reference: ImageReference,
        target: Path,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.export(
            reference,
            target,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /** See [export]; [reference] is parsed with [ImageReference.parse]. */
    public suspend fun export(
        reference: String,
        target: Path,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.export(
            reference,
            target,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /** Exports [references] into one image archive file [target], see [ImageOperations.export] and [export]. */
    public suspend fun export(
        references: List<ImageReference>,
        target: Path,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): List<TransferResult> = transfer(progress) {
        blocking.export(
            references,
            target,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /** See [export]; [references] are parsed with [ImageReference.parse]. */
    @JvmName("exportNames")
    public suspend fun export(
        references: List<String>,
        target: Path,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): List<TransferResult> = transfer(progress) {
        blocking.export(
            references,
            target,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /** Exports [reference] into an image archive written to [output] (on a virtual thread, not closed), see [export]. */
    public suspend fun export(
        reference: ImageReference,
        output: OutputStream,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.export(
            reference,
            output,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /** See [export]; [reference] is parsed with [ImageReference.parse]. */
    public suspend fun export(
        reference: String,
        output: OutputStream,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.export(
            reference,
            output,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /** Exports [references] into one image archive written to [output] (on a virtual thread, not closed), see [export]. */
    public suspend fun export(
        references: List<ImageReference>,
        output: OutputStream,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): List<TransferResult> = transfer(progress) {
        blocking.export(
            references,
            output,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /** See [export]; [references] are parsed with [ImageReference.parse]. */
    @JvmName("exportNames")
    public suspend fun export(
        references: List<String>,
        output: OutputStream,
        format: ArchiveFormat? = null,
        compression: Compression? = null,
        platforms: PlatformFilter? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): List<TransferResult> = transfer(progress) {
        blocking.export(
            references,
            output,
            format = format,
            compression = compression,
            platforms = platforms,
            progress = it,
        )
    }

    /**
     * Copies [source] to [destination], registry to registry, see [ImageOperations.copy].
     *
     * @param platforms which platforms to copy; `null` for all (keeps the digest), a subset changes the digest
     * @param parallelism how many blobs are copied at once; `null` for the default (3)
     * @param referrers whether referrers (signatures, SBOMs, attestations) are copied too, see
     *   [de.cmdjulian.kirc.image.CopyOption.INCLUDE_REFERRERS]
     * @param mount whether blobs are mounted when both repositories are in the same registry, see
     *   [de.cmdjulian.kirc.image.CopyOption.NO_MOUNT]
     * @param destinationClient the blocking client that writes [destination] (not closed), see
     *   [de.cmdjulian.kirc.image.CopyOption.destinationClient]; `null` for this one. The overloads taking a
     *   [SuspendingRegistryClient] use its [SuspendingRegistryClient.blocking] client.
     * @param progress receives the progress of every blob in the caller's coroutine context, see
     *   [SuspendingImageOperations]
     */
    public suspend fun copy(
        source: ImageReference,
        destination: ImageReference,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        referrers: Boolean = false,
        mount: Boolean = true,
        destinationClient: RegistryClient? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.copy(
            source,
            destination,
            platforms = platforms,
            parallelism = parallelism,
            referrers = referrers,
            mount = mount,
            destinationClient = destinationClient,
            progress = it,
        )
    }

    /** See [copy]; the references are parsed with [ImageReference.parse]. */
    public suspend fun copy(
        source: String,
        destination: String,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        referrers: Boolean = false,
        mount: Boolean = true,
        destinationClient: RegistryClient? = null,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = transfer(progress) {
        blocking.copy(
            source,
            destination,
            platforms = platforms,
            parallelism = parallelism,
            referrers = referrers,
            mount = mount,
            destinationClient = destinationClient,
            progress = it,
        )
    }

    /**
     * Copies [source] to [destination], writing it with [destinationClient] (not closed), e.g. one with other
     * credentials; see the overload with a blocking client for the other arguments.
     */
    public suspend fun copy(
        source: ImageReference,
        destination: ImageReference,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        referrers: Boolean = false,
        mount: Boolean = true,
        destinationClient: SuspendingRegistryClient,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = copy(source, destination, platforms, parallelism, referrers, mount, destinationClient.blocking, progress)

    /** See [copy]; the references are parsed with [ImageReference.parse]. */
    public suspend fun copy(
        source: String,
        destination: String,
        platforms: PlatformFilter? = null,
        parallelism: Int? = null,
        referrers: Boolean = false,
        mount: Boolean = true,
        destinationClient: SuspendingRegistryClient,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = copy(source, destination, platforms, parallelism, referrers, mount, destinationClient.blocking, progress)

    /** Runs [call] on a virtual thread with the listener that brings [progress] into the caller's context. */
    private suspend fun <T> transfer(progress: (suspend (ProgressEvent) -> Unit)?, call: (ProgressListener?) -> T): T =
        withProgress(progress) { listener -> threads.onVirtualThread { call(listener) } }

    override fun toString(): String = "SuspendingImageOperations($blocking)"
}
