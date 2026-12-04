package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.archive.ArchiveFormat
import de.cmdjulian.kirc.archive.Compression
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.RepositoryRef

/**
 * Options of [ImageOperations.pull].
 *
 * @property platforms which platforms to pull; default [PlatformFilter.current], like `docker pull`
 * @property parallelism how many blobs are downloaded at once; `null` (default) is 3 like `docker pull`, at most
 *   [RegistryClient.maxParallelTransfers]
 * @property progress receives the progress of every blob
 */
public class PullOptions private constructor(builder: Builder) {
    public val platforms: PlatformFilter = builder.platforms
    public val parallelism: Int? = builder.parallelism
    public val progress: ProgressListener = builder.progress

    /** A builder with the values of these options. */
    public fun toBuilder(): Builder = Builder().platforms(platforms).parallelism(parallelism).progress(progress)

    override fun toString(): String = "PullOptions(platforms=$platforms, parallelism=$parallelism)"

    /** Builds [PullOptions]. */
    public class Builder internal constructor() {
        internal var platforms: PlatformFilter = PlatformFilter.current()
        internal var parallelism: Int? = null
        internal var progress: ProgressListener = ProgressListener.NONE

        /** Which platforms to pull. */
        public fun platforms(platforms: PlatformFilter): Builder = apply { this.platforms = platforms }

        /** How many blobs are downloaded at once; `null` for the default. */
        public fun parallelism(parallelism: Int?): Builder = apply { this.parallelism = checkParallelism(parallelism) }

        /** Receives the progress of every blob. */
        public fun progress(listener: ProgressListener): Builder = apply { progress = listener }

        /** The options. */
        public fun build(): PullOptions = PullOptions(this)
    }

    public companion object {
        /** The defaults. */
        @JvmField
        public val DEFAULT: PullOptions = builder().build()

        /** A builder with the defaults. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}

/**
 * Options of [ImageOperations.push].
 *
 * @property platforms which platforms of the source to push; default [PlatformFilter.all]
 * @property parallelism how many blobs are uploaded at once; `null` (default) is
 *   [RegistryClient.maxParallelTransfers] (5 unless configured), like `docker push`
 * @property progress receives the progress of every blob
 * @property mountFrom a repository of the target registry that is known to have the blobs; blobs the target lacks are
 *   mounted from it (cross-repository mount) instead of uploaded, falling back to an upload if that fails
 * @property layerCompression how the uncompressed layers of an image archive ([de.cmdjulian.kirc.archive.ImageArchive],
 *   e.g. the `layer.tar` files of `docker save`) are compressed while they are pushed: [Compression.GZIP] (default,
 *   like `docker push`), [Compression.ZSTD] (the image gets an OCI manifest then; at most two layers of a push are
 *   compressed and pushed at once, because each zstd encoder buffers 8 MiB: plan about 30 MiB of heap per concurrent
 *   zstd push) or [Compression.NONE] to push them uncompressed.
 *   Compressed layers and layers of other sources are pushed as they are.
 */
public class PushOptions private constructor(builder: Builder) {
    public val platforms: PlatformFilter = builder.platforms
    public val parallelism: Int? = builder.parallelism
    public val progress: ProgressListener = builder.progress
    public val mountFrom: RepositoryRef? = builder.mountFrom
    public val layerCompression: Compression = builder.layerCompression

    /** A builder with the values of these options. */
    public fun toBuilder(): Builder =
        Builder().platforms(platforms).parallelism(parallelism).progress(progress).mountFrom(mountFrom).layerCompression(layerCompression)

    override fun toString(): String =
        "PushOptions(platforms=$platforms, parallelism=$parallelism, mountFrom=$mountFrom, layerCompression=$layerCompression)"

    /** Builds [PushOptions]. */
    public class Builder internal constructor() {
        internal var platforms: PlatformFilter = PlatformFilter.all()
        internal var parallelism: Int? = null
        internal var progress: ProgressListener = ProgressListener.NONE
        internal var mountFrom: RepositoryRef? = null
        internal var layerCompression: Compression = Compression.GZIP

        /** Which platforms of the source to push. */
        public fun platforms(platforms: PlatformFilter): Builder = apply { this.platforms = platforms }

        /** How many blobs are uploaded at once; `null` for the default. */
        public fun parallelism(parallelism: Int?): Builder = apply { this.parallelism = checkParallelism(parallelism) }

        /** Receives the progress of every blob. */
        public fun progress(listener: ProgressListener): Builder = apply { progress = listener }

        /** A repository of the target registry to mount blobs from, `null` for none. */
        public fun mountFrom(repository: RepositoryRef?): Builder = apply { mountFrom = repository }

        /** How the uncompressed layers of image archives are compressed while they are pushed. */
        public fun layerCompression(compression: Compression): Builder = apply { layerCompression = compression }

        /** The options. */
        public fun build(): PushOptions = PushOptions(this)
    }

    public companion object {
        /** The defaults. */
        @JvmField
        public val DEFAULT: PushOptions = builder().build()

        /** A builder with the defaults. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}

/**
 * Options of [ImageOperations.copy].
 *
 * @property platforms which platforms to copy; default [PlatformFilter.all], which keeps the original index and its
 *   digest. A subset builds a new index with another digest, see [PlatformFilter].
 * @property parallelism how many blobs are copied at once; `null` (default) is 3, at most
 *   [RegistryClient.maxParallelTransfers]
 * @property progress receives the progress of every blob
 * @property referrers whether to copy the referrers (signatures, SBOMs, attestations attached with `subject`) of every
 *   copied manifest too, recursively; default `false`
 * @property mount whether to mount blobs from the source repository when both are in the same registry instead of
 *   uploading them; default `true`
 * @property destination the client for the destination, e.g. with other credentials; `null` (default) uses the
 *   client the operations belong to for both sides (which can hold credentials for several registries)
 */
public class CopyOptions private constructor(builder: Builder) {
    public val platforms: PlatformFilter = builder.platforms
    public val parallelism: Int? = builder.parallelism
    public val progress: ProgressListener = builder.progress
    public val referrers: Boolean = builder.referrers
    public val mount: Boolean = builder.mount
    public val destination: RegistryClient? = builder.destination

    /** A builder with the values of these options. */
    public fun toBuilder(): Builder = Builder().platforms(platforms).parallelism(parallelism).progress(progress)
        .referrers(referrers).mount(mount).destination(destination)

    override fun toString(): String =
        "CopyOptions(platforms=$platforms, parallelism=$parallelism, referrers=$referrers, mount=$mount)"

    /** Builds [CopyOptions]. */
    public class Builder internal constructor() {
        internal var platforms: PlatformFilter = PlatformFilter.all()
        internal var parallelism: Int? = null
        internal var progress: ProgressListener = ProgressListener.NONE
        internal var referrers: Boolean = false
        internal var mount: Boolean = true
        internal var destination: RegistryClient? = null

        /** Which platforms to copy. */
        public fun platforms(platforms: PlatformFilter): Builder = apply { this.platforms = platforms }

        /** How many blobs are copied at once; `null` for the default. */
        public fun parallelism(parallelism: Int?): Builder = apply { this.parallelism = checkParallelism(parallelism) }

        /** Receives the progress of every blob. */
        public fun progress(listener: ProgressListener): Builder = apply { progress = listener }

        /** Whether to copy referrers too. */
        public fun referrers(referrers: Boolean): Builder = apply { this.referrers = referrers }

        /** Whether to mount blobs within the same registry. */
        public fun mount(mount: Boolean): Builder = apply { this.mount = mount }

        /** The client for the destination, `null` for the same client. It is not closed by the copy. */
        public fun destination(client: RegistryClient?): Builder = apply { destination = client }

        /** The options. */
        public fun build(): CopyOptions = CopyOptions(this)
    }

    public companion object {
        /** The defaults. */
        @JvmField
        public val DEFAULT: CopyOptions = builder().build()

        /** A builder with the defaults. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}

private fun checkParallelism(parallelism: Int?): Int? {
    require(parallelism == null || parallelism >= 1) { "parallelism must be at least 1: $parallelism" }
    return parallelism
}

/**
 * Options of [ImageOperations.export].
 *
 * @property format the layout of the archive; default [ArchiveFormat.DOCKER_25], which every Docker version loads
 * @property compression the compression of the whole archive (like `docker save | gzip`); default
 *   [Compression.NONE]. Layers are always written as the registry stores them.
 * @property platforms which platforms of every reference to export; default [PlatformFilter.current], like
 *   `docker pull`. [ArchiveFormat.LEGACY] has no indexes: each platform becomes an image of its own there.
 * @property progress receives the progress of every blob
 */
public class ExportOptions private constructor(builder: Builder) {
    public val format: ArchiveFormat = builder.format
    public val compression: Compression = builder.compression
    public val platforms: PlatformFilter = builder.platforms
    public val progress: ProgressListener = builder.progress

    /** A builder with the values of these options. */
    public fun toBuilder(): Builder = Builder().format(format).compression(compression).platforms(platforms).progress(progress)

    override fun toString(): String = "ExportOptions(format=$format, compression=$compression, platforms=$platforms)"

    /** Builds [ExportOptions]. */
    public class Builder internal constructor() {
        internal var format: ArchiveFormat = ArchiveFormat.DOCKER_25
        internal var compression: Compression = Compression.NONE
        internal var platforms: PlatformFilter = PlatformFilter.current()
        internal var progress: ProgressListener = ProgressListener.NONE

        /** The layout of the archive. */
        public fun format(format: ArchiveFormat): Builder = apply { this.format = format }

        /** The compression of the whole archive. */
        public fun compression(compression: Compression): Builder = apply { this.compression = compression }

        /** Which platforms to export. */
        public fun platforms(platforms: PlatformFilter): Builder = apply { this.platforms = platforms }

        /** Receives the progress of every blob. */
        public fun progress(listener: ProgressListener): Builder = apply { progress = listener }

        /** The options. */
        public fun build(): ExportOptions = ExportOptions(this)
    }

    public companion object {
        /** The defaults. */
        @JvmField
        public val DEFAULT: ExportOptions = builder().build()

        /** A builder with the defaults. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}
