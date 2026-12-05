package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.Platform

/**
 * The metadata of one platform image of an archive, see [ImageArchive.ArchiveImage.metadata].
 *
 * @property index the image index the image was chosen from, `null` if the archive's image is a single manifest. For
 *   nested indexes this is the top-level one.
 * @property manifest the image manifest of the platform, with its original bytes (generated for
 *   [ArchiveFormat.LEGACY] archives)
 * @property config the image config, with its original bytes
 * @property platform the platform, from the config
 * @property repoTags the repository tags of the archive's image, e.g. `busybox:1.37.0`
 */
public class ArchiveMetadata internal constructor(
    public val index: ManifestResponse?,
    public val manifest: ManifestResponse,
    public val config: ConfigResponse,
    public val platform: Platform,
    public val repoTags: List<String>,
) {
    /** The parsed image manifest. */
    public val imageManifest: ImageManifest get() = manifest.parsed as ImageManifest

    /** The digest of the config, which Docker shows as image ID. */
    public val configDigest: Digest get() = config.digest

    override fun toString(): String = "ArchiveMetadata(${manifest.digest}, $platform, config=${config.digest}, repoTags=$repoTags)"
}
