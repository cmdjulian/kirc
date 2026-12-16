package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.TransferOption
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import java.io.OutputStream
import java.nio.file.Path

/**
 * Transfers of a registry image whose blobs are read through the blob cache: each one is read from the cache when it
 * holds it, else downloaded (and added to the cache when [cache] writes). Manifests always come from the registry.
 * Blobs read from the cache are reported to [progress] as cached. The transfers run the library's source-based
 * copy, export and push with a [RegistryImageSource], so they keep its parallelism and digest checks.
 */
internal class CachedRegistryTransfer(
    private val client: SuspendingRegistryClient,
    private val reference: ImageReference,
    cache: CacheUse,
    progress: OperationProgress,
) {
    private val source = RegistryImageSource(client.blocking, reference, cache)
    private val events = source.progressTo(progress)
    private val listener = ProgressListener { events(it) }

    /** Pulls the image into [sink], see [SuspendingImageOperations.copy]. */
    suspend fun pull(sink: ImageSink, platforms: PlatformFilter, parallelism: Int): TransferResult =
        SuspendingImageOperations.copy(source, sink, reference, platforms = platforms, parallelism = parallelism) { events(it) }

    /** Pushes the image to [destination] with [destinationClient], mounting blobs from the source repository when it can. */
    suspend fun push(
        destinationClient: SuspendingRegistryClient,
        destination: ImageReference,
        platforms: PlatformFilter,
        parallelism: Int,
    ): TransferResult {
        val repository = reference.repositoryRef
        val mountFrom = repository.takeIf { it.registry == destination.registry && it != destination.repositoryRef }
        return destinationClient.images().push(
            destination,
            source,
            platforms = platforms,
            parallelism = parallelism,
            mountFrom = mountFrom,
        ) { events(it) }
    }

    /** Exports the image as [savedAs] (default: its reference) into the archive file [target]. */
    @Suppress("LongParameterList") // the archive's shape, as the registry export takes it
    suspend fun export(
        target: Path,
        savedAs: ImageReference?,
        format: ArchiveFormat,
        compression: Compression?,
        platforms: PlatformFilter,
        parallelism: Int,
    ): TransferResult {
        val options = exportOptions(format, compression, platforms, parallelism)

        // a handful of options, the library takes them as varargs only
        @Suppress("SpreadOperator")
        val result = runInterruptibly { ImageOperations.export(source, savedAs ?: reference, target, *options) }
        return result
    }

    /** Exports the image as [savedAs] (default: its reference) into an archive written to [output]. */
    @Suppress("LongParameterList") // the archive's shape, as the registry export takes it
    suspend fun export(
        output: OutputStream,
        savedAs: ImageReference?,
        format: ArchiveFormat,
        compression: Compression?,
        platforms: PlatformFilter,
        parallelism: Int,
    ): TransferResult {
        val options = exportOptions(format, compression, platforms, parallelism)

        // a handful of options, the library takes them as varargs only
        @Suppress("SpreadOperator")
        val result = runInterruptibly { ImageOperations.export(source, savedAs ?: reference, output, *options) }
        return result
    }

    /** Loads the image into [daemon] as [savedAs]. */
    suspend fun load(
        daemon: SuspendingDockerDaemon,
        savedAs: ImageReference,
        platforms: PlatformFilter,
        compression: Compression,
        parallelism: Int,
    ): TransferResult {
        val options = buildList<ExportOption> {
            add(platforms)
            if (compression != Compression.NONE) add(compression)
            add(TransferOption.parallelism(parallelism))
            add(TransferOption.progress(listener))
        }.toTypedArray()

        // a handful of options, the library takes them as varargs only
        @Suppress("SpreadOperator")
        val result = runInterruptibly { daemon.blocking.load(source, savedAs, *options) }
        return result
    }

    private fun exportOptions(format: ArchiveFormat, compression: Compression?, platforms: PlatformFilter, parallelism: Int) =
        buildList<ExportOption> {
            add(format)
            compression?.let(::add)
            add(platforms)
            add(TransferOption.parallelism(parallelism))
            add(TransferOption.progress(listener))
        }.toTypedArray()

    override fun toString(): String = "CachedRegistryTransfer($reference via $client)"
}

/**
 * Whether [cache] holds any blob of the image [reference] (its [platforms]), read from the manifests only. A registry
 * to registry copy that would only read the cache goes through the cache only then: otherwise the library's registry
 * copy streams (with range requests on retries) as without a cache.
 */
internal suspend fun cacheHoldsAnyBlob(
    client: SuspendingRegistryClient,
    reference: ImageReference,
    cache: BlobCache,
    platforms: PlatformFilter,
): Boolean {
    val plan = PlanningSink()
    SuspendingImageOperations.copy(RegistryImageSource(client.blocking, reference), plan, reference, platforms = platforms, parallelism = 1)
    return plan.blobSizes.any { (digest, size) ->
        Digest.parseOrNull(digest)?.let { cache.lookup(Descriptor("application/octet-stream", it, size)) } != null
    }
}
