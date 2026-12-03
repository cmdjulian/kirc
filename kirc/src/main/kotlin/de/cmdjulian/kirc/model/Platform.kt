package de.cmdjulian.kirc.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * The platform an image runs on, as found in image indexes and image configs.
 *
 * All values are open strings and kept as given; [normalize] applies the normalization of
 * `github.com/containerd/platforms` (e.g. `aarch64` → `arm64`, `armhf` → `arm/v7`). Empty strings are stored as
 * `null` / empty list.
 *
 * @property os the operating system, e.g. `linux`, `windows`
 * @property architecture the CPU architecture, e.g. `amd64`, `arm64`
 * @property variant the CPU variant, e.g. `v7` for `arm`, `null` if none
 * @property osVersion the operating system version, e.g. `10.0.17763.1040` for Windows, `null` if none
 * @property osFeatures required operating system features, e.g. `win32k`
 */
@Serializable(with = PlatformSerializer::class)
public class Platform @JvmOverloads constructor(
    os: String,
    architecture: String,
    variant: String? = null,
    osVersion: String? = null,
    osFeatures: List<String> = emptyList(),
) {
    public val os: String = os
    public val architecture: String = architecture
    public val variant: String? = variant?.ifEmpty { null }
    public val osVersion: String? = osVersion?.ifEmpty { null }
    public val osFeatures: List<String> = osFeatures.toList()

    /**
     * Returns the normalized platform, like containerd's `platforms.Normalize`: lowercase os and architecture,
     * `macos` → `darwin`, architecture aliases resolved (`x86_64` → `amd64`, `aarch64` → `arm64`, `armhf` → `arm/v7`,
     * `armel` → `arm/v6`, `i386` → `386`), default variants dropped (`arm64/v8` → `arm64`, `amd64/v1` → `amd64`) or
     * added (`arm` → `arm/v7`), os features sorted and deduplicated. An empty os becomes the host os.
     */
    public fun normalize(): Platform {
        val (arch, normalizedVariant) = PlatformNormalization.normalizeArch(architecture, variant.orEmpty())
        val features = if (osFeatures.isEmpty()) osFeatures else osFeatures.sorted().distinct()
        return Platform(PlatformNormalization.normalizeOs(os), arch, normalizedVariant, osVersion, features)
    }

    /**
     * Formats the platform as `os/architecture[/variant]`, like containerd's `platforms.Format`, or `unknown` without
     * an os. OS version and features are omitted, see [formatAll].
     */
    public fun format(): String = if (os.isEmpty()) "unknown" else joinPath(os, architecture, variant.orEmpty())

    /**
     * Formats the platform including OS version and features, like containerd's `platforms.FormatAll`, e.g.
     * `windows(10.0.17763+win32k)/amd64`. The result can be parsed back with [parse].
     */
    public fun formatAll(): String {
        if (os.isEmpty()) return "unknown"
        if (osVersion == null && osFeatures.isEmpty()) return format()
        val version = encodeOsOption(osVersion.orEmpty())
        val features = osFeatures.filter { it.isNotEmpty() }.sorted().distinct().joinToString("+") { encodeOsOption(it) }
        val osPart = buildString {
            append(os)
            if (version.isNotEmpty() || features.isNotEmpty()) {
                append('(').append(version)
                if (features.isNotEmpty()) append('+').append(features)
                append(')')
            }
        }
        return joinPath(osPart, architecture, variant.orEmpty())
    }

    override fun equals(other: Any?): Boolean = other is Platform &&
        other.os == os &&
        other.architecture == architecture &&
        other.variant == variant &&
        other.osVersion == osVersion &&
        other.osFeatures == osFeatures

    override fun hashCode(): Int = listOf(os, architecture, variant, osVersion, osFeatures).hashCode()

    /** The platform as formatted by [formatAll]. */
    override fun toString(): String = formatAll()

    public companion object {
        private val SPECIFIER = Regex("^[A-Za-z0-9_.-]+$")
        private val OS_AND_OPTIONS = Regex("^([A-Za-z0-9_-]+)(?:\\(([A-Za-z0-9_.%-]*)((?:\\+[A-Za-z0-9_.%-]+)*)\\))?$")

        /** `linux/amd64`. */
        @JvmField
        public val LINUX_AMD64: Platform = Platform("linux", "amd64")

        /** `linux/arm64`. */
        @JvmField
        public val LINUX_ARM64: Platform = Platform("linux", "arm64")

        /**
         * Parses a platform specifier like containerd's `platforms.Parse`: `os`, `arch`, `os/arch`, `os/arch/variant`,
         * each os optionally followed by `(osVersion+feature+…)`. Missing parts are taken from the host. The result is
         * normalized, except that an explicit `arm64/v8` keeps its variant.
         *
         * @throws IllegalArgumentException if [specifier] is not a valid platform specifier
         */
        @JvmStatic
        public fun parse(specifier: String): Platform {
            require('*' !in specifier) { "\"$specifier\": wildcards not yet supported" }
            val parts = specifier.split('/', limit = 4)
            val osOptions = requireNotNull(OS_AND_OPTIONS.matchEntire(parts[0])) {
                "\"${parts[0]}\" is an invalid OS component of \"$specifier\""
            }
            for (part in parts.drop(1)) {
                require(SPECIFIER.matches(part)) { "\"$part\" is an invalid component of \"$specifier\"" }
            }
            val os = PlatformNormalization.normalizeOs(osOptions.groupValues[1])
            val osVersion = decodeOsOption(osOptions.groupValues[2], specifier)
            val featureGroup = osOptions.groupValues[3]
            val osFeatures = if (featureGroup.isEmpty()) emptyList() else parseOsFeatures(featureGroup.substring(1), specifier)

            return when (parts.size) {
                1 -> {
                    if (PlatformNormalization.isKnownOs(os)) {
                        val hostVariant = HostPlatform.cpuVariant
                        val variant = if (HostPlatform.arch == "arm" && hostVariant != "v7") hostVariant else ""
                        Platform(os, HostPlatform.arch, variant, osVersion, osFeatures)
                    } else {
                        var (arch, variant) = PlatformNormalization.normalizeArch(parts[0], "")
                        if (arch == "arm" && variant == "v7") variant = ""
                        require(PlatformNormalization.isKnownArch(arch)) {
                            "\"$specifier\": unknown operating system or architecture"
                        }
                        Platform(HostPlatform.os, arch, variant)
                    }
                }

                2 -> {
                    var (arch, variant) = PlatformNormalization.normalizeArch(parts[1], "")
                    if (arch == "arm" && variant == "v7") variant = ""
                    Platform(os, arch, variant, osVersion, osFeatures)
                }

                3 -> {
                    var (arch, variant) = PlatformNormalization.normalizeArch(parts[1], parts[2])
                    if (arch == "arm64" && variant.isEmpty()) variant = "v8"
                    Platform(os, arch, variant, osVersion, osFeatures)
                }

                else -> throw IllegalArgumentException("\"$specifier\": cannot parse platform specifier")
            }
        }

        /** Parses [specifier] like [parse], or returns `null` if it is invalid. */
        @JvmStatic
        public fun parseOrNull(specifier: String): Platform? = try {
            parse(specifier)
        } catch (_: IllegalArgumentException) {
            null
        }

        /**
         * The platform of the running JVM, derived from `os.name` and `os.arch` and normalized, e.g. `linux/amd64`,
         * `linux/arm64` or `linux/arm/v7`.
         */
        @JvmStatic
        public fun current(): Platform = Platform(HostPlatform.os, HostPlatform.arch, HostPlatform.cpuVariant).normalize()

        private fun parseOsFeatures(value: String, specifier: String): List<String> = value.split('+').mapNotNull {
            val raw = it.trim()
            require(raw.isNotEmpty()) { "\"$specifier\" has invalid OS features: empty os feature" }
            decodeOsOption(raw, specifier).ifEmpty { null }
        }

        private fun joinPath(vararg elements: String): String = elements.filter { it.isNotEmpty() }.joinToString("/")

        private fun encodeOsOption(value: String): String = buildString {
            for (c in value) {
                when (c) {
                    '%' -> append("%25")
                    '+' -> append("%2B")
                    '(' -> append("%28")
                    ')' -> append("%29")
                    '/' -> append("%2F")
                    else -> append(c)
                }
            }
        }

        // url.PathUnescape
        private fun decodeOsOption(value: String, specifier: String): String {
            if ('%' !in value) return value
            val out = ArrayList<Byte>(value.length)
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '%') {
                    val hex = value.substring(i + 1, minOf(i + 3, value.length))
                    require(hex.length == 2 && hex.all { it.isHexDigit() }) {
                        "\"$specifier\" has an invalid OS option \"$value\": invalid URL escape"
                    }
                    out.add(hex.toInt(16).toByte())
                    i += 3
                } else {
                    out.addAll(c.toString().encodeToByteArray().asList())
                    i++
                }
            }
            return out.toByteArray().decodeToString()
        }

        private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }
}

/** The normalization tables of containerd's `platforms/database.go`. */
internal object PlatformNormalization {
    private val KNOWN_OS = setOf(
        "aix", "android", "darwin", "dragonfly", "freebsd", "hurd", "illumos", "ios", "js", "linux", "nacl", "netbsd",
        "openbsd", "plan9", "solaris", "windows", "zos",
    )
    private val KNOWN_ARCH = setOf(
        "386", "amd64", "amd64p32", "arm", "armbe", "arm64", "arm64be", "ppc64", "ppc64le", "loong64", "mips", "mipsle",
        "mips64", "mips64le", "mips64p32", "mips64p32le", "ppc", "riscv", "riscv64", "s390", "s390x", "sparc",
        "sparc64", "wasm",
    )

    fun isKnownOs(os: String): Boolean = os in KNOWN_OS

    fun isKnownArch(arch: String): Boolean = arch in KNOWN_ARCH

    fun normalizeOs(os: String): String {
        if (os.isEmpty()) return HostPlatform.os
        val lower = os.lowercase()
        return if (lower == "macos") "darwin" else lower
    }

    fun normalizeArch(architecture: String, variant: String): Pair<String, String> {
        var arch = architecture.lowercase()
        var v = variant.lowercase()
        when (arch) {
            "i386" -> {
                arch = "386"
                v = ""
            }

            "x86_64", "x86-64", "amd64" -> {
                arch = "amd64"
                if (v == "v1") v = ""
            }

            "aarch64", "arm64" -> {
                arch = "arm64"
                when (v) {
                    "8", "v8", "v8.0" -> v = ""
                    "9", "9.0", "v9.0" -> v = "v9"
                }
            }

            "armhf" -> {
                arch = "arm"
                v = "v7"
            }

            "armel" -> {
                arch = "arm"
                v = "v6"
            }

            "arm" -> when (v) {
                "", "7" -> v = "v7"
                "5", "6", "8" -> v = "v$v"
            }
        }
        return arch to v
    }
}

/** The host platform in Go terms (`runtime.GOOS`, `runtime.GOARCH`, containerd's `cpuVariant()`). */
internal object HostPlatform {
    val os: String = goOs(System.getProperty("os.name").orEmpty())
    val arch: String = goArch(System.getProperty("os.arch").orEmpty())

    /** `v8` on arm64, the CPU's variant on arm, empty otherwise. */
    val cpuVariant: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        when (arch) {
            "arm64" -> "v8"
            "arm" -> armVariant(readCpuInfo())
            else -> ""
        }
    }

    /** Maps a Java `os.name` to Go's `GOOS`. */
    fun goOs(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.startsWith("windows") -> "windows"
            lower.startsWith("mac") || lower.startsWith("darwin") -> "darwin"
            lower == "sunos" -> "solaris"
            else -> lower.replace(" ", "")
        }
    }

    /** Maps a Java `os.arch` to Go's `GOARCH`. */
    fun goArch(name: String): String = when (val lower = name.lowercase()) {
        "x86", "i486", "i586", "i686" -> "386"
        "arm32" -> "arm"
        "loongarch64" -> "loong64"
        "ppc64el" -> "ppc64le"
        else -> PlatformNormalization.normalizeArch(lower, "").first
    }

    private fun readCpuInfo(): List<String>? = try {
        java.io.File("/proc/cpuinfo").readLines()
    } catch (_: java.io.IOException) {
        null
    }

    /**
     * `getCPUVariant` of containerd's cpuinfo_linux.go for the [lines] of `/proc/cpuinfo`, defaulting to `v7` if they
     * are `null` (not readable) or have no `Cpu architecture`.
     */
    fun armVariant(lines: List<String>?): String {
        if (lines == null) return "v7"

        fun info(key: String): String? = lines.firstNotNullOfOrNull { line ->
            val parts = line.split(':')
            if (parts.size > 1 && parts[0].trim().equals(key, ignoreCase = true)) parts[1].trim() else null
        }

        var variant = info("Cpu architecture") ?: return "v7"
        if (variant == "7" && info("model name")?.lowercase()?.startsWith("armv6-compatible") == true) variant = "6"
        return when (variant.lowercase()) {
            "8", "aarch64" -> "v8"
            "7", "7m", "?(12)", "?(13)", "?(14)", "?(15)", "?(16)", "?(17)" -> "v7"
            "6", "6tej" -> "v6"
            "5", "5t", "5te", "5tej" -> "v5"
            "4", "4t" -> "v4"
            "3" -> "v3"
            else -> "unknown"
        }
    }
}

@Serializable
private class PlatformSurrogate(
    val architecture: String = "",
    val os: String = "",
    @SerialName("os.version") val osVersion: String? = null,
    @SerialName("os.features") val osFeatures: List<String> = emptyList(),
    val variant: String? = null,
)

internal object PlatformSerializer : KSerializer<Platform> {
    override val descriptor: SerialDescriptor = PlatformSurrogate.serializer().descriptor

    override fun serialize(encoder: Encoder, value: Platform) {
        val surrogate = PlatformSurrogate(
            value.architecture,
            value.os,
            value.osVersion,
            value.osFeatures,
            value.variant,
        )
        encoder.encodeSerializableValue(PlatformSurrogate.serializer(), surrogate)
    }

    override fun deserialize(decoder: Decoder): Platform {
        val surrogate = decoder.decodeSerializableValue(PlatformSurrogate.serializer())
        return Platform(surrogate.os, surrogate.architecture, surrogate.variant, surrogate.osVersion, surrogate.osFeatures)
    }
}
