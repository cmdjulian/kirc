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

    /** The blob as it is in the archive; it can be opened at any offset. */
    override fun blob(descriptor: Descriptor): BlobSource =
        BlobSource.ranged({ offset, _ -> archive.open(descriptor.digest, offset) }, descriptor.size, descriptor.digest)

    /**
     * Prepares the push of [graph] (built from this source by [resolver]): checks the diff ids of its compressed layers
     * if asked to (see [ArchiveOption.VERIFY_DIFF_IDS]) and returns the blobs, uncompressed layers compressed with
     * [compression] unless it is [Compression.NONE].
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
        val maxParallel = when {
            !graph.blobs.any(::converts) -> Int.MAX_VALUE

            // the zstd decoder that decompressed a .tar.zst into its spool leaves its window buffers in the old generation
            // until a collection: one encoder more would not fit a small heap
            compression == Compression.ZSTD && archive.compression == Compression.ZSTD -> 1

            compression == Compression.ZSTD -> MAX_ZSTD_ENCODERS

            else -> MAX_GZIP_ENCODERS
        }
        return PushPlan(graph, blobs, maxParallel)
    }

    override fun toString(): String = "ArchiveImageSource($archive, $image)"

    /**
     * How to push an archive's image: the graph, the blobs and how many of them may be pushed at once at most:
     * [MAX_ZSTD_ENCODERS] or [MAX_GZIP_ENCODERS] if layers are compressed on the fly.
     */
    class PushPlan(val graph: ImageGraph, val blobs: BlobProvider, val maxParallel: Int)
}

/**
 * The most layers compressed with zstd at once by one push (not per process: concurrent pushes each run up to this
 * many). aircompressor's encoder buffers four windows of input (8 MiB at level 3), grown in doubling steps that are
 * humongous (old generation) arrays in G1, so each running encoder costs about 15 MiB of old generation until a
 * collection; more than two at once in one push would not fit a small heap (`resourceTest` runs one push at a time
 * with 48 MiB). Concurrent zstd pushes need that much heap each.
 */
internal const val MAX_ZSTD_ENCODERS: Int = 2

/**
 * The most layers compressed with gzip at once by one push. Each [ParallelGzipOutputStream] already compresses on
 * every core, so a second one adds no throughput, only another window of blocks: several at once outgrow a small heap
 * (`resourceTest` pushes with 48 MiB).
 */
internal const val MAX_GZIP_ENCODERS: Int = 1
