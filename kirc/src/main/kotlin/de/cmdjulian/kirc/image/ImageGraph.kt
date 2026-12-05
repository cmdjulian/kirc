package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Descriptor

/** A manifest or index of an [ImageGraph] with its original bytes. */
internal class ManifestNode(val descriptor: Descriptor, val bytes: ByteArray)

/**
 * Everything a transfer moves: the [manifests] (children first, the [root] last) and the distinct [blobs] (configs
 * and layers, without non-distributable layers, which registries do not store).
 */
internal class ImageGraph(val root: Descriptor, val manifests: List<ManifestNode>, val blobs: List<Descriptor>)
