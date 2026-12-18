package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher

/**
 * Which platforms of a multi-platform image a pull, push or copy transfers.
 *
 * - [all]: the image as it is, an image index with all its manifests (attestations included) and its original bytes
 * - [single]: the one image manifest that suits the platform best, like `docker pull --platform`; the result is a
 *   plain image manifest without index, so its digest is the digest of that manifest
 * - [matching]: every image manifest that matches (and the attestations referring to them). If that is a subset of
 *   the index, a **new index** is built for it, which has another digest than the original one.
 *
 * For an image that is a single manifest, every filter transfers that manifest; [single] and [matching] check that
 * its config's platform matches, except [current] (the default of pulls) and [host], which accept any platform like
 * `docker pull` without `--platform` does.
 *
 * It is an option of [ImageOperations.pull], [ImageOperations.push], [ImageOperations.copy] and
 * [ImageOperations.export], e.g. `images.copy(source, destination, PlatformFilter.matching(Platform.parse("linux/amd64")))`.
 */
public class PlatformFilter private constructor(
    internal val mode: Mode,
    internal val matcher: PlatformMatcher?,
    internal val requested: Platform?,
    internal val strict: Boolean,
) : PullOption,
    PushOption,
    CopyOption,
    ExportOption {
    internal enum class Mode { ALL, SINGLE, MATCHING }

    override fun toString(): String = when (mode) {
        Mode.ALL -> "PlatformFilter(all)"
        Mode.SINGLE -> "PlatformFilter(single ${requested ?: matcher})"
        Mode.MATCHING -> "PlatformFilter(matching ${requested ?: matcher})"
    }

    public companion object {
        private val ALL = PlatformFilter(Mode.ALL, null, null, false)

        /** All platforms, the image unchanged. */
        @JvmStatic
        public fun all(): PlatformFilter = ALL

        /**
         * The image for the platform of this machine, chosen like `docker pull` does ([PlatformMatcher.current]). A
         * single-manifest image is accepted whatever its platform. Same as `host(Platform.current())`.
         */
        @JvmStatic
        public fun current(): PlatformFilter = host(Platform.current())

        /**
         * The image for a machine of [platform], chosen like `docker pull` without `--platform` does on it
         * ([PlatformMatcher.host]). Like [current], and unlike [single], a single-manifest image is accepted whatever
         * its platform. E.g. `host(Platform("linux", Platform.current().architecture))` on a Mac, whose containers run
         * in a Linux VM.
         */
        @JvmStatic
        public fun host(platform: Platform): PlatformFilter = PlatformFilter(Mode.SINGLE, PlatformMatcher.host(platform), platform, false)

        /**
         * The image that suits [platform] best ([PlatformMatcher.only]), like `docker pull --platform`.
         * Matching is lenient (like containerd's `platforms.Only`: e.g. `arm64` matches `arm/v7` or `arm` if no exact
         * match exists); use `single(PlatformMatcher.onlyStrict(platform))` for exact validation.
         */
        @JvmStatic
        public fun single(platform: Platform): PlatformFilter = PlatformFilter(Mode.SINGLE, PlatformMatcher.only(platform), platform, true)

        /** The image [matcher] prefers. */
        @JvmStatic
        public fun single(matcher: PlatformMatcher): PlatformFilter = PlatformFilter(Mode.SINGLE, matcher, null, true)

        /** Every image [matcher] accepts. */
        @JvmStatic
        public fun matching(matcher: PlatformMatcher): PlatformFilter = PlatformFilter(Mode.MATCHING, matcher, null, true)

        /**
         * Every image whose platform is one of [platforms] (after normalization, see [PlatformMatcher.onlyStrict]),
         * e.g. `linux/amd64` and `linux/arm64`.
         */
        @JvmStatic
        public fun matching(platforms: List<Platform>): PlatformFilter {
            require(platforms.isNotEmpty()) { "no platforms given" }
            return PlatformFilter(Mode.MATCHING, AnyOf(platforms), platforms.singleOrNull(), true)
        }

        /** See [matching]. */
        @JvmStatic
        public fun matching(vararg platforms: Platform): PlatformFilter = matching(platforms.toList())
    }

    /** Matches any of [platforms] exactly; earlier ones are preferred. */
    private class AnyOf(private val platforms: List<Platform>) : PlatformMatcher {
        private val matchers = platforms.map { PlatformMatcher.onlyStrict(it) }

        private fun rank(platform: Platform): Int = matchers.indexOfFirst { it.matches(platform) }.let { if (it < 0) Int.MAX_VALUE else it }

        override fun matches(platform: Platform): Boolean = matchers.any { it.matches(platform) }

        override fun compare(o1: Platform, o2: Platform): Int = rank(o1).compareTo(rank(o2))

        override fun toString(): String = platforms.joinToString(prefix = "any of [", postfix = "]")
    }
}
