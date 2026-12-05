package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes

/**
 * Rebuilds the manifests of an [ImageGraph] after some of its blobs were replaced by other content (layers compressed
 * while they were pushed), like `docker push` builds the manifest of an image loaded from `docker save`.
 *
 * Children come first, so an index refers to the rebuilt manifests (and its attestation annotations to their new
 * digests). A Docker manifest that gets a zstd layer becomes an OCI manifest (Docker schema 2 has no zstd media type),
 * an index listing it becomes an OCI index, like containerd converts them. Rebuilt manifests are encoded by the model,
 * so fields it does not know are dropped; the others keep their original bytes.
 */
internal object ManifestRewriter {
    fun rewrite(graph: ImageGraph, replaced: Map<Digest, Descriptor>): ImageGraph {
        val manifests = HashMap<Digest, Descriptor>()
        val nodes = graph.manifests.map { node ->
            val updated = when (val parsed = Manifest.parse(node.bytes, node.descriptor.mediaType)) {
                is ImageManifest -> rewrite(parsed, replaced)
                is ImageIndex -> rewrite(parsed, manifests)
            } ?: return@map node
            val bytes = updated.encode()
            val descriptor =
                node.descriptor.copy(
                    mediaType = updated.mediaType ?: node.descriptor.mediaType,
                    digest = Digest.of(bytes),
                    size = bytes.size.toLong(),
                )
            manifests[node.descriptor.digest] = descriptor
            ManifestNode(descriptor, bytes)
        }
        return ImageGraph(nodes.last().descriptor, nodes, graph.blobs.map { replaced[it.digest] ?: it })
    }

    private fun rewrite(manifest: ImageManifest, replaced: Map<Digest, Descriptor>): ImageManifest? {
        if (manifest.config.digest !in replaced && manifest.layers.none { it.digest in replaced }) return null
        fun replace(descriptor: Descriptor) = replaced[descriptor.digest]
            ?.let { (val mediaType, val digest, val size) -> descriptor.copy(mediaType = mediaType, digest = digest, size = size) }
            ?: descriptor
        val updated = manifest.copy(config = replace(manifest.config), layers = manifest.layers.map(::replace))
        if (updated.mediaType != MediaTypes.DOCKER_MANIFEST ||
            updated.layers.none { it.mediaType == MediaTypes.OCI_LAYER_TAR_ZSTD }
        ) {
            return updated
        }
        return updated.copy(
            mediaType = MediaTypes.OCI_MANIFEST,
            config = updated.config.copy(mediaType = OCI_TYPES[updated.config.mediaType] ?: updated.config.mediaType),
            layers = updated.layers.map { it.copy(mediaType = OCI_TYPES[it.mediaType] ?: it.mediaType) },
        )
    }

    private fun rewrite(index: ImageIndex, manifests: Map<Digest, Descriptor>): ImageIndex? {
        if (index.manifests.none { it.digest in manifests }) return null
        val entries = index.manifests.map { entry ->
            val replacement = manifests[entry.digest]
            val reference = entry.annotations[Annotations.DOCKER_REFERENCE_DIGEST]?.let(Digest::parseOrNull)?.let { manifests[it] }
            val annotations = if (reference ==
                null
            ) {
                entry.annotations
            } else {
                entry.annotations + (Annotations.DOCKER_REFERENCE_DIGEST to reference.digest.toString())
            }
            if (replacement == null) {
                entry.copy(annotations = annotations)
            } else {
                entry.copy(
                    mediaType = replacement.mediaType,
                    digest = replacement.digest,
                    size = replacement.size,
                    annotations = annotations,
                )
            }
        }
        val oci = index.mediaType == MediaTypes.DOCKER_MANIFEST_LIST && entries.any { it.mediaType == MediaTypes.OCI_MANIFEST }
        return index.copy(mediaType = if (oci) MediaTypes.OCI_INDEX else index.mediaType, manifests = entries)
    }

    private val OCI_TYPES = mapOf(
        MediaTypes.DOCKER_CONFIG to MediaTypes.OCI_CONFIG,
        MediaTypes.DOCKER_LAYER_TAR to MediaTypes.OCI_LAYER_TAR,
        MediaTypes.DOCKER_LAYER_GZIP to MediaTypes.OCI_LAYER_TAR_GZIP,
        MediaTypes.DOCKER_FOREIGN_LAYER_TAR to MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR,
        MediaTypes.DOCKER_FOREIGN_LAYER_GZIP to MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR_GZIP,
    )
}
