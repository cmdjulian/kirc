package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.image.BlobProvider
import de.cmdjulian.kirc.image.Conversion
import de.cmdjulian.kirc.image.ImageGraph
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.MediaTypes

/** [ImageArchive.ArchiveImage.source]: an image of an archive as [ImageSource], with what a push needs beyond it. */
internal class ArchiveImageSource(private val archive: ImageArchive, private val image: ImageArchive.ArchiveImage) : ImageSource {
    override fun root(): Descriptor = image.root

    override fun manifest(descriptor: Descriptor): ByteArray = archive.resolver.manifest(descriptor).bytes()

    /** The blob as it is in the archive; it can be opened at any offset (a compressed archive skips to it). */
    override fun blob(descriptor: Descriptor): BlobSource =
        BlobSource.ranged({ offset, _ -> archive.open(descriptor.digest, offset) }, descriptor.size, descriptor.digest)

    /**
     * Prepares the push of [graph] (built from this source by [resolver]): checks the diff ids of its layers (see
     * [ArchiveOptions.verifyDiffIds]) and returns the blobs, uncompressed layers compressed with [compression] unless
     * it is [Compression.NONE]. A compressed archive is read one blob after the other in archive order
     * ([PushPlan.sequential]), so its blobs come in that order.
     */
    fun plan(graph: ImageGraph, resolver: Resolver, compression: Compression): PushPlan {
        val layers = archive.diffIds(graph.manifests.map { it.descriptor })
        for ((layer, diffId) in layers) {
            // an uncompressed layer is its diff id; it is verified while it is read
            if (archive.compressionOf(layer.digest) == Compression.NONE && layer.digest != diffId) {
                throw DigestMismatchException(diffId, layer.digest, "diff id mismatch: uncompressed layer ${layer.digest} of $archive is listed as $diffId in its config")
            }
        }
        if (archive.verifyDiffIds) archive.verifyLayers(layers.filter { archive.compressionOf(it.first.digest) != Compression.NONE })

        fun converts(descriptor: Descriptor): Boolean = compression != Compression.NONE &&
            Compression.ofLayer(descriptor.mediaType) == Compression.NONE &&
            !MediaTypes.isNonDistributable(descriptor.mediaType) &&
            archive.compressionOf(descriptor.digest) == Compression.NONE

        val blobs = object : BlobProvider {
            override fun open(descriptor: Descriptor): BlobSource = resolver.cachedBlob(descriptor) ?: blob(descriptor)

            override fun conversion(descriptor: Descriptor): Conversion? {
                if (!converts(descriptor)) return null
                return Conversion(compression.layerMediaType(docker = descriptor.mediaType == MediaTypes.DOCKER_LAYER_TAR)) { track ->
                    CompressingInputStream(DigestingInputStream(track(archive.open(descriptor.digest)), descriptor.digest, descriptor.size), compression)
                }
            }
        }
        val sequential = !archive.randomAccess
        val ordered = if (sequential) ImageGraph(graph.root, graph.manifests, graph.blobs.sortedBy { archive.ordinal(it.digest) }) else graph
        return PushPlan(ordered, blobs, sequential)
    }

    override fun toString(): String = "ArchiveImageSource($archive, $image)"

    /** How to push an archive's image: the graph (blobs in reading order), the blobs, whether one at a time. */
    class PushPlan(val graph: ImageGraph, val blobs: BlobProvider, val sequential: Boolean)
}
