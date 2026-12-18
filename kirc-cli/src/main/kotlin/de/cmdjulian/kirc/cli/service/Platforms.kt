package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ArchiveMetadata
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher

/** [raw] platform values with comma separated values split into one entry each, blanks dropped. */
internal fun splitPlatforms(raw: List<String>): List<String> = raw.flatMap { it.split(',') }.map(String::trim).filter(String::isNotEmpty)

/** [value] (`os/arch[/variant]`) as a platform. */
internal fun parsePlatform(value: String): Platform =
    Platform.parseOrNull(value) ?: throw InvalidRequestException("invalid platform: $value")

/**
 * The platform the CLI selects without `--platform` (and without a configured `platform`): this machine's on Linux,
 * else Linux on this machine's architecture (`linux/arm64` on an Apple Silicon Mac), like Docker Desktop, whose
 * containers run in a Linux VM: images for macOS hardly exist, and the Linux ones are what runs there.
 */
internal fun defaultPlatform(host: Platform = Platform.current()): Platform =
    if (host.os == "linux") host else Platform("linux", host.architecture, host.variant).normalize()

/**
 * [PlatformFilter.host] of [defaultPlatform]: the best image of an index for it, a single-manifest image whatever its
 * platform, like `docker pull` without `--platform`. [PlatformFilter.current] on Linux.
 */
internal fun defaultPlatformFilter(): PlatformFilter = PlatformFilter.host(defaultPlatform())

/**
 * [SuspendingImageOperations.resolve] for [platform] ([defaultPlatform]), as lenient as [defaultPlatformFilter]: the
 * best image of an index for it, a single-manifest image whatever its platform (`resolve` has no [PlatformFilter]
 * overload).
 */
internal suspend fun SuspendingImageOperations.resolveDefault(
    reference: ImageReference,
    platform: Platform = defaultPlatform(),
): ResolvedImage = lenient(
    platform = platform,
    current = { resolve(reference) },
    select = { resolve(reference, it) },
    selectAny = { resolve(reference, AnyPlatform) },
    fromIndex = { it.index != null },
)

/** [SuspendingImageArchive.metadata] of [image] for [platform] ([defaultPlatform]), as lenient as [resolveDefault]. */
internal suspend fun SuspendingImageArchive.metadataDefault(
    image: ImageArchive.ArchiveImage,
    platform: Platform = defaultPlatform(),
): ArchiveMetadata = lenient(
    platform = platform,
    current = { metadata(image) },
    select = { metadata(image, it) },
    selectAny = { metadata(image, AnyPlatform) },
    fromIndex = { it.index != null },
)

/**
 * The image for [platform] like [PlatformFilter.host] selects it: the best image of an index for [platform] by
 * [select] (strict, like `--platform`); else a single-manifest image whatever its platform ([selectAny], [fromIndex]
 * false), the only case where lenient and strict selection differ. An index without an image for [platform] fails with
 * the error of [select], which names [platform]. On this machine's platform it is [current], the library's own lenient
 * selection. [select] matches like [PlatformMatcher.host] for [platform], which is not Windows.
 */
private suspend fun <T> lenient(
    platform: Platform,
    current: suspend () -> T,
    select: suspend (Platform) -> T,
    selectAny: suspend () -> T,
    fromIndex: (T) -> Boolean,
): T {
    if (platform == Platform.current()) return current()
    return try {
        select(platform)
    } catch (e: PlatformNotFoundException) {
        val any = try {
            selectAny()
        } catch (_: PlatformNotFoundException) {
            throw e
        }
        if (fromIndex(any)) throw e else any
    }
}

/** Accepts every platform, prefers none. */
private object AnyPlatform : PlatformMatcher {
    override fun matches(platform: Platform): Boolean = true

    override fun compare(o1: Platform, o2: Platform): Int = 0

    override fun toString(): String = "any platform"
}

/**
 * The platforms a transfer selects: all with [all], else [platforms] (none: [defaultPlatformFilter]). [all] and
 * [platforms] exclude each other.
 */
internal fun platformFilter(platforms: List<String>, all: Boolean = false): PlatformFilter {
    if (all) {
        if (platforms.isNotEmpty()) throw InvalidRequestException("--all and --platform exclude each other")
        return PlatformFilter.all()
    }
    val parsed = platforms.map(::parsePlatform)
    return when (parsed.size) {
        0 -> defaultPlatformFilter()
        1 -> PlatformFilter.single(parsed.single())
        else -> PlatformFilter.matching(parsed)
    }
}

/** The one platform [platforms] names for [operation], `null` for none; more than one is refused. */
internal fun singlePlatform(platforms: List<String>, operation: String?): Platform? {
    if (platforms.size > 1) throw InvalidRequestException("${operation ?: "this command"} accepts at most one --platform")
    return platforms.singleOrNull()?.let(::parsePlatform)
}
