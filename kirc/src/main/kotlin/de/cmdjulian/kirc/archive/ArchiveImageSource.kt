package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.image.BlobProvider
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.Conversion
import de.cmdjulian.kirc.image.ImageGraph
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.ParallelGzipOutputStream
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.MediaTypes

/** [ImageArchive.ArchiveImage.source]: an image of an archive as [ImageSource], with what a push needs beyond it. */
internal class ArchiveImageSource(internal val archive: ImageArchive, private val image: ImageArchive.ArchiveImage) : ImageSource {
    override fun root(): Descriptor = image.root

    override fun manifest(descriptor: Descriptor): ByteArray = archive.resolver.manifest(descriptor).bytes()

    /** The blob as it is in the archive; it can be opened at any offset (a compressed archive skips to it). */
    override fun blob(descriptor: Descriptor): BlobSource =
        BlobSource.ranged({ offset, _ -> archive.open(descriptor.digest, offset) }, descriptor.size, descriptor.digest)

    /**
     * Prepares the push of [graph] (built from this source by [resolver]): checks the diff ids of its layers (see
     * [ArchiveOption.NO_DIFF_ID_VERIFICATION]) and returns the blobs, uncompressed layers compressed with [compression] unless
     * it is [Compression.NONE]. A compressed archive is read one blob after the other in archive order
     * ([PushPlan.maxParallel] 1), so its blobs come in that order.
     */
    fun plan(graph: ImageGraph, resolver: Resolver, compression: Compression): PushPlan {
        val layers = archive.diffIds(graph.manifests.map { it.descriptor })
        for ((layer, diffId) in layers) {
            // an uncompressed layer is its diff id; it is verified while it is read
            if (archive.compressionOf(layer.digest) == Compression.NONE && layer.digest != diffId) {
                throw DigestMismatchException(
                    diffId,
                    layer.digest,
                    "diff id mismatch: uncompressed layer ${layer.digest} of $archive is listed as $diffId in its config",
                )
            }
        }
        if (archive.verifyDiffIds) archive.verifyLayers(layers.filter { archive.compressionOf(it.layer.digest) != Compression.NONE })

        fun converts(descriptor: Descriptor): Boolean = compression != Compression.NONE &&
            Compression.ofLayer(descriptor.mediaType) == Compression.NONE &&
            !MediaTypes.isNonDistributable(descriptor.mediaType) &&
            archive.compressionOf(descriptor.digest) == Compression.NONE

        val blobs = object : BlobProvider {
            override fun open(descriptor: Descriptor): BlobSource = resolver.cachedBlob(descriptor) ?: blob(descriptor)

            override fun conversion(descriptor: Descriptor): Conversion? {
                if (!converts(descriptor)) return null
                return Conversion(compression.layerMediaType(docker = descriptor.mediaType == MediaTypes.DOCKER_LAYER_TAR)) { track ->
                    CompressingInputStream(
                        DigestingInputStream(track(archive.open(descriptor.digest)), descriptor.digest, descriptor.size),
                        compression,
                    )
                }
            }
        }
        val sequential = !archive.randomAccess
        val ordered =
            if (sequential) ImageGraph(graph.root, graph.manifests, graph.blobs.sortedBy { archive.ordinal(it.digest) }) else graph
        val maxParallel = when {
            sequential -> 1
            compression == Compression.ZSTD && graph.blobs.any(::converts) -> MAX_ZSTD_ENCODERS
            else -> Int.MAX_VALUE
        }
        return PushPlan(ordered, blobs, maxParallel)
    }

    override fun toString(): String = "ArchiveImageSource($archive, $image)"

    /**
     * How to push an archive's image: the graph (blobs in reading order), the blobs and how many of them may be pushed
     * at once at most: one for a compressed archive (read one blob after the other), [MAX_ZSTD_ENCODERS] if layers are
     * compressed with zstd on the fly.
     */
    class PushPlan(val graph: ImageGraph, val blobs: BlobProvider, val maxParallel: Int)
}

/**
 * The most layers compressed with zstd at once by one push (not per process: concurrent pushes each run up to this
 * many). aircompressor's encoder buffers four windows of input (8 MiB at level 3), grown in doubling steps that are
 * humongous (old generation) arrays in G1, so each running encoder costs about 15 MiB of old generation until a
 * collection; more than two at once in one push would not fit a small heap (`resourceTest` runs one push at a time
 * with 48 MiB). Concurrent zstd pushes need that much heap each. gzip needs no limit: it holds a bounded window of
 * 128 KiB blocks (about 256 KiB each, two per core, see [ParallelGzipOutputStream]) in small arrays.
 */
internal const val MAX_ZSTD_ENCODERS: Int = 2
