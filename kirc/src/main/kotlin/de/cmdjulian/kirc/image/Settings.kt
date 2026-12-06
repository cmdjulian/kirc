package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.RepositoryRef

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
    val savedAs: SavedAs? = null,
    val parallelism: Int? = null,
) {
    companion object {
        fun of(options: Array<out ExportOption>): ExportSettings {
            val set = OptionSet(options)
            return ExportSettings(
                set.take<ArchiveFormat>() ?: ArchiveFormat.DOCKER_25,
                set.take<Compression>() ?: Compression.NONE,
                set.take<PlatformFilter>() ?: PlatformFilter.current(),
                set.take<ProgressOption>()?.listener ?: ProgressListener.NONE,
                set.take<SavedAs>(),
                set.take<Parallelism>()?.blobs,
            ).also { set.finish() }
        }
    }
}
