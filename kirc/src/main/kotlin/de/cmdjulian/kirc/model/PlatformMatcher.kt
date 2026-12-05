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
            // containerd merges the two sorted lists; normalized features are sorted and distinct, so this is the same
            normalized.osFeatures.containsAll(n.osFeatures)
    }
}

private class Ordered(platforms: List<Platform>) : LessMatcher() {
    private val matchers = platforms.map(::ExactMatcher)

    override fun matches(platform: Platform): Boolean = matchers.any { it.matches(platform) }

    /**
     * The first matcher that matches either platform decides: the platform it matches is preferred, if it matches both
     * the one with more os features. Platforms no matcher matches are compared again without their os features.
     */
    override fun less(p1: Platform, p2: Platform): Boolean {
        val matcher = matchers.firstOrNull { it.matches(p1) || it.matches(p2) }
        if (matcher != null) return preferredBy(matcher, p1, p2)
        val hasFeatures = p1.osFeatures.isNotEmpty() || p2.osFeatures.isNotEmpty()
        return hasFeatures && less(p1.withoutFeatures(), p2.withoutFeatures())
    }

    private fun preferredBy(matcher: ExactMatcher, p1: Platform, p2: Platform): Boolean {
        if (!matcher.matches(p1)) return false
        return !matcher.matches(p2) || p1.osFeatures.size > p2.osFeatures.size
    }
}

/** containerd's `windowsMatchComparer`: matching platforms with higher OS versions first. */
private class WindowsHost(private val matcher: ExactMatcher) : LessMatcher() {
    override fun matches(platform: Platform): Boolean = matcher.matches(platform)

    override fun less(p1: Platform, p2: Platform): Boolean {
        val m1 = matches(p1)
        val m2 = matches(p2)
        if (m1 && m2) return p1.osVersion.orEmpty() > p2.osVersion.orEmpty()
        return m1
    }
}

private fun Platform.withoutFeatures(): Platform = Platform(os, architecture, variant, osVersion)

private fun Platform.withoutFirstFeature(feature: String): Platform {
    val index = osFeatures.indexOf(feature)
    if (index < 0) return this
    return Platform(os, architecture, variant, osVersion, osFeatures.filterIndexed { i, _ -> i != index })
}

private fun Platform.withVariant(variant: String?): Platform = Platform(os, architecture, variant, osVersion, osFeatures)

private fun Platform.withArchitecture(architecture: String, variant: String?): Platform =
    Platform(os, architecture, variant, osVersion, osFeatures)

/** The arm64 versions `v<major>.<minor>` down to `v<major>` an arm64 variant runs, in order. */
private data class Arm64Versions(val major: Int, val newestMinor: Int)

/** The arm64 versions each arm64 variant runs, newest first (containerd's `arm64vector`). */
private val ARM64_VERSIONS: Map<String, List<Arm64Versions>> = buildMap {
    put("v8", listOf(Arm64Versions(8, 0)))
    for (minor in 0..9) put("v8.$minor", listOf(Arm64Versions(8, minor)))
    put("v9", listOf(Arm64Versions(9, 0), Arm64Versions(8, 5)))
    for (minor in 0..7) put("v9.$minor", listOf(Arm64Versions(9, minor), Arm64Versions(8, minOf(minor + 5, 9))))
}

/** containerd's `platformVector`: [platform] followed by the platforms it can run, most preferred first. */
private fun platformVector(platform: Platform): List<Platform> = when (platform.architecture) {
    "amd64" -> buildList {
        add(platform)
        addAll(platform.olderVariants(oldest = 1))
        add(platform.withArchitecture("386", null))
    }

    "arm" -> listOf(platform) + platform.olderVariants(oldest = 5)

    "arm64" -> arm64Vector(platform)

    else -> listOf(platform)
}

/** The variants `v<n-1>` down to `v<oldest>` of a platform with variant `v<n>`, none for other variants. */
private fun Platform.olderVariants(oldest: Int): List<Platform> {
    val version = variant.orEmpty().removePrefix("v").toIntOrNull() ?: return emptyList()
    return (version - 1 downTo oldest).map { withVariant("v$it") }
}

/** arm64 runs older arm64 versions and then 32-bit arm from `v8` down. Unknown variants (e.g. `v7`, `v10`) run nothing, like upstream. */
private fun arm64Vector(platform: Platform): List<Platform> {
    val versions = ARM64_VERSIONS[platform.variant ?: "v8"] ?: return emptyList()
    val arm64 = versions.flatMap { [major, newestMinor] ->
        (newestMinor downTo 0).map { minor -> platform.withVariant(if (minor == 0) "v$major" else "v$major.$minor") }
    }
    // every known arm64 variant is a v8.x or v9.x, which run arm/v8
    return arm64 + platformVector(platform.withArchitecture("arm", "v8"))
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
            // a host runs containers of its own LTSC release and the one before
            val newest = COMPAT_LTSC_RELEASES.indexOfLast { host.build >= it }
            return container.build in COMPAT_LTSC_RELEASES[maxOf(newest - 1, 0)]..host.build
        }

        private fun String.toUnsignedOrNull(max: Int): Int? =
            if (isNotEmpty() && all { it in '0'..'9' }) toIntOrNull()?.takeIf { it <= max } else null
    }
}

/** Exposes the Windows compatibility check to tests. */
internal fun windowsHostRunsContainer(hostBuild: Int, containerBuild: Int): Boolean =
    WindowsVersion.isCompatible(WindowsVersion(10, 0, hostBuild), WindowsVersion(10, 0, containerBuild))
