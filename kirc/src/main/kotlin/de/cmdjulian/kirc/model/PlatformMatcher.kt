package de.cmdjulian.kirc.model

/**
 * Decides which platforms are acceptable and which of them is preferred, like containerd's `platforms.MatchComparer`
 * (which is what Docker uses to pick a manifest from an index).
 *
 * As a [Comparator], preferred platforms sort first: `compare(a, b) < 0` means `a` is preferred over `b`. Platforms
 * that do not match sort after matching ones.
 */
public interface PlatformMatcher : Comparator<Platform> {
    /** Returns whether [platform] is acceptable. */
    public fun matches(platform: Platform): Boolean

    /** Returns the most preferred matching platform of [candidates], the first one on ties, or `null` if none matches. */
    public fun select(candidates: Iterable<Platform>): Platform? = candidates.filter(::matches).minWithOrNull(this)

    public companion object {
        /**
         * Matches [platform] and the platforms it can run, preferring the closest, like `platforms.Only`: `amd64`
         * runs `386`, `amd64/v3` runs `amd64/v2` and `amd64/v1`, `arm64` runs `arm/v8` down to `arm/v5`,
         * `arm64/v9.x` runs the matching `v8.x`, `arm/v7` runs `arm/v6` and `arm/v5`. Windows OS versions must be
         * compatible with the host build.
         */
        @JvmStatic
        public fun only(platform: Platform): PlatformMatcher = Ordered(platformVector(platform.normalize()))

        /** Matches [platform] only (after normalization, so `arm64` still matches `arm64/v8`), like `platforms.OnlyStrict`. */
        @JvmStatic
        public fun onlyStrict(platform: Platform): PlatformMatcher = Ordered(listOf(platform.normalize()))

        /**
         * The matcher the Docker daemon uses on a host running [platform] (`platforms.Default()`): [only] for
         * non-Windows hosts; on Windows hosts, compatible OS versions, preferring the highest one.
         */
        @JvmStatic
        public fun host(platform: Platform): PlatformMatcher =
            if (platform.os == "windows") WindowsHost(ExactMatcher(platform)) else only(platform)

        /** [host] for [Platform.current]: the matcher `docker pull` uses on this machine. */
        @JvmStatic
        public fun current(): PlatformMatcher = host(Platform.current())
    }
}

/** A [PlatformMatcher] defined by a Go style `Less` function. */
private abstract class LessMatcher : PlatformMatcher {
    abstract fun less(p1: Platform, p2: Platform): Boolean

    override fun compare(o1: Platform, o2: Platform): Int = when {
        less(o1, o2) -> -1
        less(o2, o1) -> 1
        else -> 0
    }
}

/** containerd's `NewMatcher`: equal after normalization, os features a subset, compatible Windows version. */
private class ExactMatcher(platform: Platform) {
    private val normalized = platform.normalize()
    private val windows = platform.os == "windows"
    private val windowsVersion = if (windows) WindowsVersion.parse(platform.osVersion.orEmpty()) else null

    fun matches(platform: Platform): Boolean {
        val candidate = if (windows) platform.withoutFirstFeature("win32k") else platform
        val n = candidate.normalize()
        return normalized.os == n.os &&
            normalized.architecture == n.architecture &&
            normalized.variant == n.variant &&
            (windowsVersion == null || windowsVersion.matches(candidate.osVersion.orEmpty())) &&
            isSubset(n.osFeatures, normalized.osFeatures)
    }
}

private class Ordered(platforms: List<Platform>) : LessMatcher() {
    private val matchers = platforms.map(::ExactMatcher)

    override fun matches(platform: Platform): Boolean = matchers.any { it.matches(platform) }

    override fun less(p1: Platform, p2: Platform): Boolean {
        for (m in matchers) {
            val p1m = m.matches(p1)
            val p2m = m.matches(p2)
            if (p1m && !p2m) return true
            if (p1m || p2m) {
                if (p1m && p2m && p1.osFeatures.size != p2.osFeatures.size) return p1.osFeatures.size > p2.osFeatures.size
                return false
            }
        }
        if (p1.osFeatures.isNotEmpty() || p2.osFeatures.isNotEmpty()) {
            return less(p1.withoutFeatures(), p2.withoutFeatures())
        }
        return false
    }
}

/** containerd's `windowsMatchComparer`: matching platforms with higher OS versions first. */
private class WindowsHost(private val matcher: ExactMatcher) : LessMatcher() {
    override fun matches(platform: Platform): Boolean = matcher.matches(platform)

    override fun less(p1: Platform, p2: Platform): Boolean {
        val m1 = matches(p1)
        val m2 = matches(p2)
        if (m1 && m2) return p1.osVersion.orEmpty() > p2.osVersion.orEmpty()
        return m1 && !m2
    }
}

/** Whether every feature of [want] is in [have]; both sorted. */
private fun isSubset(want: List<String>, have: List<String>): Boolean {
    if (want.isEmpty()) return true
    if (have.size < want.size) return false
    var j = 0
    for (feature in want) {
        var found = false
        while (j < have.size) {
            if (feature == have[j]) {
                found = true
                j++
                break
            }
            if (feature < have[j]) return false
            j++
        }
        if (!found) return false
    }
    return true
}

private fun Platform.withoutFeatures(): Platform = Platform(os, architecture, variant, osVersion)

private fun Platform.withoutFirstFeature(feature: String): Platform {
    val index = osFeatures.indexOf(feature)
    if (index < 0) return this
    return Platform(os, architecture, variant, osVersion, osFeatures.filterIndexed { i, _ -> i != index })
}

private val ARM64_VERSIONS: Map<String, Pair<List<Int>, List<Int>>> = buildMap {
    put("v8", listOf(8) to listOf(0))
    for (minor in 0..9) put("v8.$minor", listOf(8) to listOf(minor))
    put("v9", listOf(9, 8) to listOf(0, 5))
    for (minor in 0..7) put("v9.$minor", listOf(9, 8) to listOf(minor, minOf(minor + 5, 9)))
}

/** containerd's `platformVector`: [platform] followed by the platforms it can run, most preferred first. */
private fun platformVector(platform: Platform): List<Platform> {
    fun variantOf(v: String) = Platform(platform.os, platform.architecture, v, platform.osVersion, platform.osFeatures)
    val vector = mutableListOf(platform)
    when (platform.architecture) {
        "amd64" -> {
            val version = platform.variant.orEmpty().removePrefix("v").toIntOrNull()
            if (version != null && version > 1) {
                for (v in version - 1 downTo 1) vector += variantOf("v$v")
            }
            vector += Platform(platform.os, "386", null, platform.osVersion, platform.osFeatures)
        }

        "arm" -> {
            val version = platform.variant.orEmpty().removePrefix("v").toIntOrNull()
            if (version != null && version > 5) {
                for (v in version - 1 downTo 5) vector += variantOf("v$v")
            }
        }

        "arm64" -> {
            var variant = platform.variant ?: "v8"
            vector.clear()
            // unknown arm64 variants (e.g. v7, v10) match nothing, like upstream
            val versions = ARM64_VERSIONS[variant] ?: return vector
            versions.first.forEachIndexed { i, major ->
                for (minor in versions.second[i] downTo 0) {
                    vector += variantOf(if (minor == 0) "v$major" else "v$major.$minor")
                }
            }
            if (variant.startsWith("v8") || variant.startsWith("v9")) variant = "v8"
            vector += platformVector(Platform(platform.os, "arm", variant, platform.osVersion, platform.osFeatures))
        }
    }
    return vector
}

/** A Windows `major.minor.build` version and the host/container compatibility rules of containerd. */
private class WindowsVersion(val major: Int, val minor: Int, val build: Int) {
    private val isEmpty get() = major == 0 && minor == 0 && build == 0

    /** `windowsVersionMatcher.Match`: whether a container with [osVersion] runs on this host version. */
    fun matches(osVersion: String): Boolean = isEmpty || osVersion.isEmpty() || isCompatible(this, parse(osVersion))

    companion object {
        const val LTSC2022 = 20348
        const val LTSC2025 = 26100
        private val COMPAT_LTSC_RELEASES = intArrayOf(LTSC2022, LTSC2025)
        private val EMPTY = WindowsVersion(0, 0, 0)

        fun parse(value: String): WindowsVersion {
            if (value.count { it == '.' } < 2) return EMPTY
            val parts = value.split('.')
            val major = parts[0].toUnsignedOrNull(255) ?: return EMPTY
            val minor = parts[1].toUnsignedOrNull(255) ?: return EMPTY
            val build = parts[2].toUnsignedOrNull(65535) ?: return EMPTY
            return WindowsVersion(major, minor, build)
        }

        fun isCompatible(host: WindowsVersion, container: WindowsVersion): Boolean {
            if (host.major != container.major || host.minor != container.minor) return false
            if (host.build < LTSC2022) return host.build == container.build
            var supported = LTSC2022
            for (i in COMPAT_LTSC_RELEASES.indices.reversed()) {
                if (host.build >= COMPAT_LTSC_RELEASES[i]) {
                    supported = if (i == 0) COMPAT_LTSC_RELEASES[i] else COMPAT_LTSC_RELEASES[i - 1]
                    break
                }
            }
            return container.build in supported..host.build
        }

        private fun String.toUnsignedOrNull(max: Int): Int? =
            if (isNotEmpty() && all { it in '0'..'9' }) toIntOrNull()?.takeIf { it <= max } else null
    }
}

/** Exposes the Windows compatibility check to tests. */
internal fun windowsHostRunsContainer(hostBuild: Int, containerBuild: Int): Boolean =
    WindowsVersion.isCompatible(WindowsVersion(10, 0, hostBuild), WindowsVersion(10, 0, containerBuild))
