package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest

/** [image] (a single image manifest) with every layer descriptor's size replaced by -1, as a broken manifest has it. */
fun withNegativeLayerSizes(image: TestImage): TestImage {
    val manifest = ImageManifest.parse(image.manifestBytes())
    val bytes = manifest.copy(layers = manifest.layers.map { it.copy(size = -1) }).encode()
    val root = image.root.copy(digest = Digest.of(bytes), size = bytes.size.toLong())
    return TestImage(root, mapOf(root.digest to StoredManifest(root.mediaType, bytes)), image.blobs)
}
