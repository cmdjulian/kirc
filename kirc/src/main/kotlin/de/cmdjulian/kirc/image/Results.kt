package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.Platform

/**
 * One platform image of a reference, see [ImageOperations.resolve].
 *
 * @property reference the reference that was resolved
 * @property index the image index the reference points to, `null` if it points to an image manifest directly. For
 *   nested indexes this is the top-level one.
 * @property manifest the image manifest of the platform (never an index), with its original bytes
 * @property config the image config, with its original bytes
 * @property platform the platform: from the index entry, or from the config if the reference points to a manifest
 *   or the entry has no platform
 */
public class ResolvedImage internal constructor(
    public val reference: ImageReference,
    public val index: ManifestResponse?,
    public val manifest: ManifestResponse,
    public val config: ConfigResponse,
    public val platform: Platform,
) {
    /** The digest of [index], `null` if there is none. */
    public val indexDigest: Digest? get() = index?.digest

    /** The digest of the platform's image manifest. */
    public val manifestDigest: Digest get() = manifest.digest

    /** The digest the reference points to: [indexDigest] if there is an index, else [manifestDigest]. */
    public val digest: Digest get() = indexDigest ?: manifestDigest

    /** The parsed image manifest. */
    public val imageManifest: ImageManifest get() = manifest.parsed as ImageManifest

    /** A descriptor of the image manifest with its [platform]. */
    public val descriptor: Descriptor get() = Descriptor(manifest.mediaType, manifest.digest, manifest.size.toLong(), platform = platform)

    override fun toString(): String = "ResolvedImage($reference, $platform, manifest=$manifestDigest, index=$indexDigest)"
}

/**
 * The result of [ImageOperations.pull], [ImageOperations.push] and [ImageOperations.copy].
 *
 * @property reference the reference that was pulled from, or pushed or copied to
 * @property root the descriptor of the top-level manifest or index that was transferred (tagged at the destination).
 *   For a single platform taken from an index it is the platform's manifest, with its platform.
 * @property manifests all transferred manifests and indexes, children first, [root] last
 * @property blobs all blobs of the transferred images (configs and layers), whether they were transferred or existed
 * @property transferredBytes the number of blob bytes actually transferred (not existing or mounted)
 */
public class TransferResult internal constructor(
    public val reference: ImageReference,
    public val root: Descriptor,
    public val manifests: List<Descriptor>,
    public val blobs: List<Descriptor>,
    public val transferredBytes: Long,
) {
    /** The digest of [root]. */
    public val digest: Digest get() = root.digest

    override fun toString(): String =
        "TransferResult($reference, ${root.digest}, ${manifests.size} manifests, ${blobs.size} blobs, $transferredBytes bytes transferred)"
}
