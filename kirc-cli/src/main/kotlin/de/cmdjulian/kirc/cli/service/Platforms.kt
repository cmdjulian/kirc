package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform

/** [raw] platform values with comma separated values split into one entry each, blanks dropped. */
internal fun splitPlatforms(raw: List<String>): List<String> = raw.flatMap { it.split(',') }.map(String::trim).filter(String::isNotEmpty)

/** [value] (`os/arch[/variant]`) as a platform. */
internal fun parsePlatform(value: String): Platform =
    Platform.parseOrNull(value) ?: throw InvalidRequestException("invalid platform: $value")

/**
 * The platforms a transfer selects: all with [all], else [platforms] (none: the current platform). [all] and
 * [platforms] exclude each other.
 */
internal fun platformFilter(platforms: List<String>, all: Boolean = false): PlatformFilter {
    if (all) {
        if (platforms.isNotEmpty()) throw InvalidRequestException("--all and --platform exclude each other")
        return PlatformFilter.all()
    }
    val parsed = platforms.map(::parsePlatform)
    return when (parsed.size) {
        0 -> PlatformFilter.current()
        1 -> PlatformFilter.single(parsed.single())
        else -> PlatformFilter.matching(parsed)
    }
}

/** The one platform [platforms] names for [operation], `null` for none; more than one is refused. */
internal fun singlePlatform(platforms: List<String>, operation: String?): Platform? {
    if (platforms.size > 1) throw InvalidRequestException("${operation ?: "this command"} accepts at most one --platform")
    return platforms.singleOrNull()?.let(::parsePlatform)
}
