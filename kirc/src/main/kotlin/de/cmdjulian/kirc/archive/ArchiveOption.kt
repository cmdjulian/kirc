package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.OptionSet

/**
 * An option of [ImageArchive.open], passed as trailing argument like the options of `java.nio.file.Files`:
 * `ImageArchive.open(path, ArchiveOption.maxEntries(10_000), ArchiveOption.NO_DIFF_ID_VERIFICATION)`. Options left
 * out keep their defaults; each kind may be given once.
 */
public sealed interface ArchiveOption {
    public companion object {
        /**
         * Pushing an image of the archive does not first check every compressed layer against the diff id its config
         * lists. By default it does (decompressing and hashing each such layer, one more read of it). Uncompressed
         * layers are always checked while they are read, compressed ones always against their digest.
         */
        @JvmField
        public val NO_DIFF_ID_VERIFICATION: ArchiveOption = NoDiffIdVerification

        /**
         * The largest zstd window ([bytes], at least 1 KiB) accepted when decompressing the archive or a layer; a
         * frame asking for more is rejected before memory is allocated for it. Default 128 MiB, like `zstd -d`.
         */
        @JvmStatic
        public fun maxZstdWindow(bytes: Long): ArchiveOption {
            require(bytes >= 1024) { "maxZstdWindow must be at least 1 KiB: $bytes" }
            return MaxZstdWindow(bytes)
        }

        /**
         * How many [bytes] of JSON (manifests, configs, `manifest.json`, …) a compressed archive may keep in memory
         * after its first read; default 64 MiB. Uncompressed archives read them from the file when needed.
         */
        @JvmStatic
        public fun maxMetadata(bytes: Long): ArchiveOption {
            require(bytes > 0) { "maxMetadata must be positive: $bytes" }
            return MaxMetadata(bytes)
        }

        /**
         * How many file and link entries ([count]) an archive may have (each takes a little memory while it is open);
         * default 100,000, far more than any image has.
         */
        @JvmStatic
        public fun maxEntries(count: Int): ArchiveOption {
            require(count > 0) { "maxEntries must be positive: $count" }
            return MaxEntries(count)
        }
    }
}

internal data object NoDiffIdVerification : ArchiveOption {
    override fun toString(): String = "ArchiveOption.NO_DIFF_ID_VERIFICATION"
}

internal data class MaxZstdWindow(val bytes: Long) : ArchiveOption {
    override fun toString(): String = "ArchiveOption.maxZstdWindow($bytes)"
}

internal data class MaxMetadata(val bytes: Long) : ArchiveOption {
    override fun toString(): String = "ArchiveOption.maxMetadata($bytes)"
}

internal data class MaxEntries(val count: Int) : ArchiveOption {
    override fun toString(): String = "ArchiveOption.maxEntries($count)"
}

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
