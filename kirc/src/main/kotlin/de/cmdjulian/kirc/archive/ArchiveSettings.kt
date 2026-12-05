package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.OptionSet

/** The resolved [ArchiveOption]s of [ImageArchive.open]. */
internal class ArchiveSettings(
    val verifyDiffIds: Boolean = true,
    val maxZstdWindow: Long = Compression.DEFAULT_MAX_ZSTD_WINDOW,
    val maxMetadata: Long = TarContent.DEFAULT_MAX_METADATA,
    val maxEntries: Int = TarContent.DEFAULT_MAX_ENTRIES,
) {
    override fun toString(): String =
        "ArchiveSettings(verifyDiffIds=$verifyDiffIds, maxZstdWindow=$maxZstdWindow, maxMetadata=$maxMetadata, maxEntries=$maxEntries)"

    companion object {
        val DEFAULT = ArchiveSettings()

        fun of(options: Array<out ArchiveOption>): ArchiveSettings {
            if (options.isEmpty()) return DEFAULT
            val set = OptionSet(options)
            return ArchiveSettings(
                verifyDiffIds = set.take<NoDiffIdVerification>() == null,
                maxZstdWindow = set.take<MaxZstdWindow>()?.bytes ?: Compression.DEFAULT_MAX_ZSTD_WINDOW,
                maxMetadata = set.take<MaxMetadata>()?.bytes ?: TarContent.DEFAULT_MAX_METADATA,
                maxEntries = set.take<MaxEntries>()?.count ?: TarContent.DEFAULT_MAX_ENTRIES,
            ).also { set.finish() }
        }
    }
}
