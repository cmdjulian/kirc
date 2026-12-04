package de.cmdjulian.kirc.archive

/** The layout of an image archive (a tar file). */
public enum class ArchiveFormat {
    /**
     * What `docker save` writes since Docker 25: an OCI image layout (`oci-layout`, `index.json`, `blobs/`) plus the
     * `manifest.json` and `repositories` of the older format, so every Docker version and containerd load it.
     */
    DOCKER_25,

    /** A plain OCI image layout (`oci-layout`, `index.json`, `blobs/`), as `skopeo copy … oci-archive:` writes it. */
    OCI,

    /**
     * What `docker save` wrote before Docker 25: `manifest.json` naming a config file and one `layer.tar` per layer,
     * plus `repositories`; no manifests.
     */
    LEGACY,
}

/**
 * Options of [ImageArchive.open].
 *
 * @property verifyDiffIds whether pushing an archive's image first checks every compressed layer against the diff
 *   id its config lists (decompressing and hashing it, one more read of each such layer); default `true`.
 *   Uncompressed layers are always checked while they are read, compressed ones always against their digest.
 * @property maxZstdWindow the largest zstd window (bytes) accepted when decompressing the archive or a layer; a frame
 *   asking for more is rejected before memory is allocated for it. Default 128 MiB, like `zstd -d`.
 * @property maxMetadata how many bytes of JSON (manifests, configs, `manifest.json`, …) a compressed archive may keep
 *   in memory after its first read; default 64 MiB. Uncompressed archives read them from the file when needed.
 * @property maxEntries how many file and link entries an archive may have (each takes a little memory while it is
 *   open); default 100,000, far more than any image has
 */
public class ArchiveOptions private constructor(builder: Builder) {
    public val verifyDiffIds: Boolean = builder.verifyDiffIds
    public val maxZstdWindow: Long = builder.maxZstdWindow
    public val maxMetadata: Long = builder.maxMetadata
    public val maxEntries: Int = builder.maxEntries

    /** A builder with the values of these options. */
    public fun toBuilder(): Builder =
        Builder().verifyDiffIds(verifyDiffIds).maxZstdWindow(maxZstdWindow).maxMetadata(maxMetadata).maxEntries(maxEntries)

    override fun toString(): String =
        "ArchiveOptions(verifyDiffIds=$verifyDiffIds, maxZstdWindow=$maxZstdWindow, maxMetadata=$maxMetadata, maxEntries=$maxEntries)"

    /** Builds [ArchiveOptions]. */
    public class Builder internal constructor() {
        internal var verifyDiffIds: Boolean = true
        internal var maxZstdWindow: Long = Compression.DEFAULT_MAX_ZSTD_WINDOW
        internal var maxMetadata: Long = TarContent.DEFAULT_MAX_METADATA
        internal var maxEntries: Int = TarContent.DEFAULT_MAX_ENTRIES

        /** Whether pushes check the diff ids of compressed layers first. */
        public fun verifyDiffIds(verify: Boolean): Builder = apply { verifyDiffIds = verify }

        /** The largest zstd window accepted, in bytes. */
        public fun maxZstdWindow(bytes: Long): Builder = apply {
            require(bytes >= 1024) { "maxZstdWindow must be at least 1 KiB: $bytes" }
            maxZstdWindow = bytes
        }

        /** How much JSON a compressed archive may keep in memory, in bytes. */
        public fun maxMetadata(bytes: Long): Builder = apply {
            require(bytes > 0) { "maxMetadata must be positive: $bytes" }
            maxMetadata = bytes
        }

        /** How many entries an archive may have. */
        public fun maxEntries(count: Int): Builder = apply {
            require(count > 0) { "maxEntries must be positive: $count" }
            maxEntries = count
        }

        /** The options. */
        public fun build(): ArchiveOptions = ArchiveOptions(this)
    }

    public companion object {
        /** The defaults. */
        @JvmField
        public val DEFAULT: ArchiveOptions = builder().build()

        /** A builder with the defaults. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}
