package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RelativeReference
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag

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
 * images.pull(ImageReference.parse("busybox:1.37.0"), target, PlatformFilter.all(), TransferOption.parallelism(4))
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
 * - [TransferOption.parallelism] (also [parallelism]): how many blobs are downloaded at once; default 3 like
 *   `docker pull`, at most [RegistryClient.maxParallelTransfers]. With parallelism > 1, the largest blob is streamed
 *   straight into the archive while up to `N - 1` further blobs are prefetched concurrently into owner-only temporary
 *   spool files (capped by a 512 MiB byte budget); `parallelism(1)` streams every blob directly with no temp files.
 */
public sealed interface ExportOption {
    public companion object {
        /** Sends the progress of every blob to [listener]; the same option as [TransferOption.progress]. */
        @JvmStatic
        public fun progress(listener: ProgressListener): ProgressOption = TransferOption.progress(listener)

        /** How many [blobs] are downloaded at once (at least 1); the same option as [TransferOption.parallelism]. */
        @JvmStatic
        public fun parallelism(blobs: Int): TransferOption = TransferOption.parallelism(blobs)

        /**
         * Writes [reference] into the archive's `manifest.json` (`RepoTags`), `repositories`, and `index.json`
         * annotations while still pulling from the source reference. Only valid when exporting a single image.
         *
         * @throws IllegalArgumentException if [reference]'s name does not parse back to it (a registry like `registry`,
         *   see [ImageReference])
         */
        @JvmStatic
        public fun savedAs(reference: ImageReference): ExportOption = SavedAs(reference)

        /**
         * Writes the registry-less [reference] into the archive like `docker save` of a local image names it, while still
         * pulling from the source reference: `RepoTags` and `repositories` get the familiar name (`team/app:1`, `app:1`),
         * the `index.json` annotation the name Docker loads it as (`docker.io/team/app:1`, `docker.io/library/app:1`).
         * Without tag and digest the tag is `latest`. Only valid when exporting a single image.
         *
         * @throws InvalidReferenceException if a single component [reference] is too long for Docker Hub's `library/`
         *   prefix (more than 255 characters with it)
         */
        @JvmStatic
        public fun savedAs(reference: RelativeReference): ExportOption = SavedAs(reference)
    }
}

/**
 * An option of the transfers [ImageOperations.pull], [ImageOperations.push], [ImageOperations.copy] and
 * [ImageOperations.export]; see [parallelism] and [progress]. Both are [ExportOption]s too (also available as
 * [ExportOption.parallelism] and [ExportOption.progress]).
 */
public sealed interface TransferOption :
    PullOption,
    PushOption,
    CopyOption,
    ExportOption {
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

internal class SavedAs private constructor(val familiarName: String, val fullName: String, val tag: Tag?) : ExportOption {
    constructor(reference: ImageReference) : this(reference.familiarName, reference.toString(), reference.tag) {
        reference.requireSavableName()
    }

    // like `docker save` of a local image: Docker files a registry-less name under Docker Hub, and the containerd image
    // store names the image after the fully qualified `io.containerd.image.name`, so it is written qualified
    constructor(reference: RelativeReference) : this(reference.withRegistry(Registry.DOCKER_HUB))

    fun repoTag(): String? = tag?.let { "$familiarName:${it.value}" }

    override fun toString(): String = "ExportOption.savedAs($fullName)"
}
