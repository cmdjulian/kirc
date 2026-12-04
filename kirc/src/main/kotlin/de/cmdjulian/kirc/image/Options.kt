package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.RepositoryRef

// The options of the image operations are typed markers passed as trailing arguments, like the options of
// java.nio.file.Files.copy: an operation accepts every option that implements its marker, options left out keep their
// defaults, and each kind of option may be given once (two of a kind throw IllegalArgumentException). All markers are
// sealed: the options are the kirc types implementing them and those the factories and constants return.

/**
 * An option of [ImageOperations.pull]:
 *
 * - a [PlatformFilter]: which platforms to pull; default [PlatformFilter.current], like `docker pull`
 * - [TransferOption.parallelism]: how many blobs are downloaded at once; default 3 like `docker pull`, at most
 *   [RegistryClient.maxParallelTransfers]
 * - [TransferOption.progress]: receives the progress of every blob
 *
 * ```kotlin
 * images.pull("busybox:1.37.0", target, PlatformFilter.all(), TransferOption.parallelism(4))
 * ```
 */
public sealed interface PullOption

/**
 * An option of [ImageOperations.push]:
 *
 * - a [PlatformFilter]: which platforms of the source to push; default [PlatformFilter.all]
 * - [TransferOption.parallelism]: how many blobs are uploaded at once; default
 *   [RegistryClient.maxParallelTransfers] (5 unless configured), like `docker push`
 * - [TransferOption.progress]: receives the progress of every blob
 * - [mountFrom]: a repository of the target registry to mount blobs from
 * - a [Compression]: how the uncompressed layers of an image archive ([de.cmdjulian.kirc.archive.ImageArchive], e.g.
 *   the `layer.tar` files of `docker save`) are compressed while they are pushed: [Compression.GZIP] (default, like
 *   `docker push`), [Compression.ZSTD] (the image gets an OCI manifest then; at most two layers of a push are
 *   compressed and pushed at once, because each zstd encoder buffers 8 MiB: plan about 30 MiB of heap per concurrent
 *   zstd push) or [Compression.NONE] to push them uncompressed. Compressed layers and layers of other sources are
 *   pushed as they are.
 */
public sealed interface PushOption {
    public companion object {
        /**
         * A [repository] of the target registry that is known to have the blobs: blobs the target lacks are mounted
         * from it (cross-repository mount) instead of uploaded, falling back to an upload if that fails.
         */
        @JvmStatic
        public fun mountFrom(repository: RepositoryRef): PushOption = MountFrom(repository)

        /** See [mountFrom]; [repository] is parsed with [RepositoryRef.parse], e.g. `registry.example.com/team/base`. */
        @JvmStatic
        public fun mountFrom(repository: String): PushOption = mountFrom(RepositoryRef.parse(repository))
    }
}

/**
 * An option of [ImageOperations.copy]:
 *
 * - a [PlatformFilter]: which platforms to copy; default [PlatformFilter.all], which keeps the original index and its
 *   digest. A subset builds a new index with another digest, see [PlatformFilter].
 * - [TransferOption.parallelism]: how many blobs are copied at once; default 3, at most
 *   [RegistryClient.maxParallelTransfers]
 * - [TransferOption.progress]: receives the progress of every blob
 * - [INCLUDE_REFERRERS], [NO_MOUNT], [destinationClient]
 */
public sealed interface CopyOption {
    public companion object {
        /**
         * Copies the referrers (signatures, SBOMs, attestations attached with `subject`) of every copied manifest too,
         * recursively. By default they are not copied.
         */
        @JvmField
        public val INCLUDE_REFERRERS: CopyOption = IncludeReferrers

        /**
         * Uploads every blob even when source and destination are in the same registry. By default such blobs are
         * mounted from the source repository instead.
         */
        @JvmField
        public val NO_MOUNT: CopyOption = NoMount

        /**
         * Writes the destination with [client], e.g. one with other credentials; it is not closed by the copy. By
         * default the client the operations belong to is used for both sides (it can hold credentials for several
         * registries).
         */
        @JvmStatic
        public fun destinationClient(client: RegistryClient): CopyOption = DestinationClient(client)
    }
}

/**
 * An option of [ImageOperations.export]:
 *
 * - an [ArchiveFormat]: the layout of the archive; default [ArchiveFormat.DOCKER_25], which every Docker version loads
 * - a [Compression]: the compression of the whole archive (like `docker save | gzip`); default [Compression.NONE].
 *   Layers are always written as the registry stores them.
 * - a [PlatformFilter]: which platforms of every reference to export; default [PlatformFilter.current], like
 *   `docker pull`. [ArchiveFormat.LEGACY] has no indexes: each platform becomes an image of its own there.
 * - [progress] (the same as [TransferOption.progress]): receives the progress of every blob
 */
public sealed interface ExportOption {
    public companion object {
        /** Sends the progress of every blob to [listener]; the same option as [TransferOption.progress]. */
        @JvmStatic
        public fun progress(listener: ProgressListener): ProgressOption = TransferOption.progress(listener)
    }
}

/**
 * An option of the transfers [ImageOperations.pull], [ImageOperations.push] and [ImageOperations.copy]; see
 * [parallelism] and [progress]. [progress] is an [ExportOption] of [ImageOperations.export] too (also available as
 * [ExportOption.progress]).
 */
public sealed interface TransferOption :
    PullOption,
    PushOption,
    CopyOption {
    public companion object {
        /**
         * How many [blobs] are transferred at once (at least 1). The defaults are those of Docker: 3 for pulls and
         * copies (at most [RegistryClient.maxParallelTransfers]), [RegistryClient.maxParallelTransfers] (5 unless
         * configured) for pushes.
         */
        @JvmStatic
        public fun parallelism(blobs: Int): TransferOption {
            require(blobs >= 1) { "parallelism must be at least 1: $blobs" }
            return Parallelism(blobs)
        }

        /** Sends the progress of every blob to [listener]; an option of exports too. */
        @JvmStatic
        public fun progress(listener: ProgressListener): ProgressOption = ProgressOption(listener)
    }
}

/**
 * Sends the progress of every blob of a pull, push, copy or export to a [ProgressListener]; get it from
 * [TransferOption.progress].
 */
public class ProgressOption internal constructor(internal val listener: ProgressListener) :
    TransferOption,
    ExportOption {
    override fun toString(): String = "TransferOption.progress($listener)"
}

internal data class Parallelism(val blobs: Int) : TransferOption {
    override fun toString(): String = "TransferOption.parallelism($blobs)"
}

internal data class MountFrom(val repository: RepositoryRef) : PushOption {
    override fun toString(): String = "PushOption.mountFrom($repository)"
}

internal data object IncludeReferrers : CopyOption {
    override fun toString(): String = "CopyOption.INCLUDE_REFERRERS"
}

internal data object NoMount : CopyOption {
    override fun toString(): String = "CopyOption.NO_MOUNT"
}

internal class DestinationClient(val client: RegistryClient) : CopyOption {
    override fun toString(): String = "CopyOption.destinationClient($client)"
}

/**
 * The options of one call, at most one of each kind (an enum is one kind, every other option type is one). Settings
 * [take] the kinds they know and [finish] rejects what is left.
 */
internal class OptionSet(options: Array<out Any?>) {
    val byKind: HashMap<Class<*>, Any> = HashMap()

    init {
        for (option in options) {
            requireNotNull(option) { "options must not be null" }
            val kind = (option as? Enum<*>)?.declaringJavaClass ?: option.javaClass
            val previous = byKind.putIfAbsent(kind, option)
            require(previous == null) { "conflicting options $previous and $option: each kind of option may be given once" }
        }
    }

    inline fun <reified T : Any> take(): T? = byKind.remove(T::class.java) as T?

    fun finish() {
        require(byKind.isEmpty()) { "unsupported options: ${byKind.values.joinToString()}" }
    }
}

/** The resolved [PullOption]s. */
internal class PullSettings(val platforms: PlatformFilter, val parallelism: Int?, val progress: ProgressListener) {
    companion object {
        fun of(options: Array<out PullOption>): PullSettings {
            val set = OptionSet(options)
            return PullSettings(
                set.take<PlatformFilter>() ?: PlatformFilter.current(),
                set.take<Parallelism>()?.blobs,
                set.take<ProgressOption>()?.listener ?: ProgressListener.NONE,
            ).also { set.finish() }
        }
    }
}

/** The resolved [PushOption]s. */
internal class PushSettings(
    val platforms: PlatformFilter,
    val parallelism: Int?,
    val progress: ProgressListener,
    val mountFrom: RepositoryRef?,
    val layerCompression: Compression,
) {
    companion object {
        fun of(options: Array<out PushOption>): PushSettings {
            val set = OptionSet(options)
            return PushSettings(
                set.take<PlatformFilter>() ?: PlatformFilter.all(),
                set.take<Parallelism>()?.blobs,
                set.take<ProgressOption>()?.listener ?: ProgressListener.NONE,
                set.take<MountFrom>()?.repository,
                set.take<Compression>() ?: Compression.GZIP,
            ).also { set.finish() }
        }
    }
}

/** The resolved [CopyOption]s. */
internal class CopySettings(
    val platforms: PlatformFilter,
    val parallelism: Int?,
    val progress: ProgressListener,
    val referrers: Boolean,
    val mount: Boolean,
    val destination: RegistryClient?,
) {
    companion object {
        fun of(options: Array<out CopyOption>): CopySettings {
            val set = OptionSet(options)
            return CopySettings(
                set.take<PlatformFilter>() ?: PlatformFilter.all(),
                set.take<Parallelism>()?.blobs,
                set.take<ProgressOption>()?.listener ?: ProgressListener.NONE,
                set.take<IncludeReferrers>() != null,
                set.take<NoMount>() == null,
                set.take<DestinationClient>()?.client,
            ).also { set.finish() }
        }
    }
}

/** The resolved [ExportOption]s. */
internal class ExportSettings(
    val format: ArchiveFormat = ArchiveFormat.DOCKER_25,
    val compression: Compression = Compression.NONE,
    val platforms: PlatformFilter = PlatformFilter.current(),
    val progress: ProgressListener = ProgressListener.NONE,
) {
    companion object {
        fun of(options: Array<out ExportOption>): ExportSettings {
            val set = OptionSet(options)
            return ExportSettings(
                set.take<ArchiveFormat>() ?: ArchiveFormat.DOCKER_25,
                set.take<Compression>() ?: Compression.NONE,
                set.take<PlatformFilter>() ?: PlatformFilter.current(),
                set.take<ProgressOption>()?.listener ?: ProgressListener.NONE,
            ).also { set.finish() }
        }
    }
}
