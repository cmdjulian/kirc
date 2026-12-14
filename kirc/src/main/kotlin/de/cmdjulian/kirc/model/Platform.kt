package de.cmdjulian.kirc.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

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
    public val os: String,
    public val architecture: String,
    variant: String? = null,
    osVersion: String? = null,
    osFeatures: List<String> = emptyList(),
) {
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
     * `windows(10.0.17763+win32k)/amd64`. The result of a normalized platform with an os and an architecture can be
     * parsed back with [parse]. Without an os it is `unknown`, which [parse] rejects; without an architecture it is
     * just the os, and [parse] fills in the host's architecture.
     */
    public fun formatAll(): String {
        if (os.isEmpty()) return "unknown"
        val version = encodeOsOption(osVersion.orEmpty())
        val features = osFeatures.filter { it.isNotEmpty() }.sorted().distinct().joinToString("+") { encodeOsOption(it) }
        val options = if (features.isEmpty()) version else "$version+$features"
        val osPart = if (options.isEmpty()) os else "$os($options)"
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
        // specifierRe and osRe of containerd's platforms.go, osRe with named groups
        private val SPECIFIER = Regex("^[A-Za-z0-9_.-]+$")
        private val OS_AND_OPTIONS =
            Regex("^(?<os>[A-Za-z0-9_-]+)(?:\\((?<version>[A-Za-z0-9_.%-]*)(?<features>(?:\\+[A-Za-z0-9_.%-]+)*)\\))?$")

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
            val os = parseOsComponent(parts[0], specifier)
            for (part in parts.drop(1)) {
                require(SPECIFIER.matches(part)) { "\"$part\" is an invalid component of \"$specifier\"" }
            }
            return when (parts.size) {
                1 -> if (PlatformNormalization.isKnownOs(os.name)) os.onHostArchitecture() else hostOsWithArchitecture(parts[0], specifier)
                2 -> os.platform(PlatformNormalization.normalizeArch(parts[1], "").withoutDefaultArmVariant())
                3 -> os.platform(PlatformNormalization.normalizeArch(parts[1], parts[2]).withExplicitArm64Variant())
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

        /** The `os(osVersion+feature+…)` component of a platform specifier, os normalized and options decoded. */
        private data class OsComponent(val name: String, val osVersion: String, val osFeatures: List<String>) {
            fun platform(arch: Arch): Platform = Platform(name, arch.architecture, arch.variant, osVersion, osFeatures)

            /** The host's architecture; its variant only on `arm` if it is not the default `v7`. */
            fun onHostArchitecture(): Platform {
                val hostVariant = HostPlatform.cpuVariant
                return platform(Arch(HostPlatform.arch, if (HostPlatform.arch == "arm" && hostVariant != "v7") hostVariant else ""))
            }
        }

        private fun parseOsComponent(component: String, specifier: String): OsComponent {
            val match = requireNotNull(OS_AND_OPTIONS.matchEntire(component)) {
                "\"$component\" is an invalid OS component of \"$specifier\""
            }
            val features = match.groups["features"]?.value.orEmpty()
            return OsComponent(
                PlatformNormalization.normalizeOs(match.groups["os"]!!.value),
                decodeOsOption(match.groups["version"]?.value.orEmpty(), specifier),
                if (features.isEmpty()) emptyList() else parseOsFeatures(features.substring(1), specifier),
            )
        }

        /** A specifier of one component that is no known os: an architecture on the host os. */
        private fun hostOsWithArchitecture(component: String, specifier: String): Platform {
            val (architecture, variant) = PlatformNormalization.normalizeArch(component, "").withoutDefaultArmVariant()
            require(PlatformNormalization.isKnownArch(architecture)) { "\"$specifier\": unknown operating system or architecture" }
            return Platform(HostPlatform.os, architecture, variant)
        }

        // Parsing keeps `arm` without variant (its default `v7`) but an explicit `arm64/v8`.
        private fun Arch.withoutDefaultArmVariant(): Arch = if (architecture == "arm" && variant == "v7") Arch("arm", "") else this

        private fun Arch.withExplicitArm64Variant(): Arch = if (architecture == "arm64" && variant.isEmpty()) Arch("arm64", "v8") else this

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
            val out = ByteArrayOutputStream(value.length)
            var i = 0
            while (i < value.length) {
                if (value[i] == '%') {
                    out.write(decodeEscape(value, i, specifier))
                    i += 3
                } else {
                    out.writeBytes(value[i].toString().encodeToByteArray())
                    i++
                }
            }
            return out.toByteArray().decodeToString()
        }

        /** The byte of the escape `%XX` at [index] of [value]. */
        private fun decodeEscape(value: String, index: Int, specifier: String): Int {
            val hex = value.substring(index + 1, minOf(index + 3, value.length))
            require(hex.length == 2 && hex.all { it.isHexDigit() }) {
                "\"$specifier\" has an invalid OS option \"$value\": invalid URL escape"
            }
            return hex.toInt(16)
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

    /** `normalizeArch` of containerd: the canonical architecture and variant for aliases and default variants. */
    fun normalizeArch(architecture: String, variant: String): Arch {
        val v = variant.lowercase()
        return when (val arch = architecture.lowercase()) {
            "i386" -> Arch("386", "")
            "x86_64", "x86-64", "amd64" -> Arch("amd64", if (v == "v1") "" else v)
            "aarch64", "arm64" -> Arch("arm64", normalizeArm64Variant(v))
            "armhf" -> Arch("arm", "v7")
            "armel" -> Arch("arm", "v6")
            "arm" -> Arch("arm", normalizeArmVariant(v))
            else -> Arch(arch, v)
        }
    }

    private fun normalizeArm64Variant(variant: String): String = when (variant) {
        "8", "v8", "v8.0" -> ""
        "9", "9.0", "v9.0" -> "v9"
        else -> variant
    }

    private fun normalizeArmVariant(variant: String): String = when (variant) {
        "", "7" -> "v7"
        "5", "6", "8" -> "v$variant"
        else -> variant
    }
}

/** An architecture and its variant, empty if none. */
internal data class Arch(val architecture: String, val variant: String)

/** The host platform in Go terms (`runtime.GOOS`, `runtime.GOARCH`, containerd's `cpuVariant()`). */
internal object HostPlatform {
    val os: String = goOs(System.getProperty("os.name").orEmpty())
    val arch: String = goArch(System.getProperty("os.arch").orEmpty())

    /** `v8` on arm64, the CPU's variant on arm, empty otherwise. */
    val cpuVariant: String by lazy {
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
        else -> PlatformNormalization.normalizeArch(lower, "").architecture
    }

    private fun readCpuInfo(): List<String>? = try {
        File("/proc/cpuinfo").readLines()
    } catch (_: IOException) {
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
