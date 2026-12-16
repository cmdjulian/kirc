package de.cmdjulian.kirc.cli.supplychain.nvd

import de.cmdjulian.kirc.cli.supplychain.sbom.compareJavaVersionKeys
import de.cmdjulian.kirc.cli.supplychain.sbom.javaVersionKey

/**
 * A CPE 2.3 name in its formatted string binding:
 * `cpe:2.3:part:vendor:product:version:update:edition:language:sw_edition:target_sw:target_hw:other`. Components keep
 * their escapes; `*` is any value, `-` not applicable.
 */
internal data class Cpe(
    val part: String,
    val vendor: String,
    val product: String,
    val version: String,
    val update: String = ANY,
    val swEdition: String = ANY,
) {
    /** `part:vendor:product`, what NVD is asked about (`virtualMatchString=cpe:2.3:a:oracle:jdk`). */
    val productKey: String get() = "$part:$vendor:$product".lowercase()

    /** The CPE match string of every version of this product, e.g. `cpe:2.3:a:oracle:jdk`. */
    val productMatchString: String get() = "cpe:2.3:$productKey"

    companion object {
        /** Any value. */
        const val ANY = "*"

        /** Not applicable. */
        const val NA = "-"

        private const val COMPONENTS = 13
        private const val MIN_COMPONENTS = 5

        /** Parses a CPE 2.3 formatted string, or returns null when [value] is none. Missing trailing components are `*`. */
        fun parse(value: String): Cpe? {
            val parts = splitUnescaped(value.trim())
            if (parts.size !in MIN_COMPONENTS..COMPONENTS) return null
            if (!parts[0].equals("cpe", ignoreCase = true) || parts[1] != "2.3") return null
            fun at(i: Int) = parts.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: ANY
            if (parts[3].isEmpty() || parts[4].isEmpty()) return null
            return Cpe(at(2).lowercase(), parts[3].lowercase(), parts[4].lowercase(), at(5), at(6), at(9))
        }

        private fun splitUnescaped(value: String): List<String> {
            val parts = ArrayList<String>()
            val current = StringBuilder()
            var escaped = false
            for (c in value) {
                when {
                    escaped -> {
                        current.append(c)
                        escaped = false
                    }

                    c == '\\' -> {
                        current.append(c)
                        escaped = true
                    }

                    c == ':' -> {
                        parts += current.toString()
                        current.clear()
                    }

                    else -> current.append(c)
                }
            }
            parts += current.toString()
            return parts
        }
    }
}

/** How a CVE affects an installed CPE: the criterion that matched and the first fixed version when NVD names one. */
internal data class CpeMatchResult(val criteria: String, val fixedIn: String?)

/** How the versions of a CPE product are compared, and what an exact version in a match criterion means. */
internal sealed interface VersionScheme {
    /** Compares [a] and [b] (a CPE version with its update field), or returns null when one cannot be compared. */
    fun compare(a: String, aUpdate: String?, b: String, bUpdate: String?): Int?

    /** Whether the [installed] version is affected by a criterion naming the exact version [version] with [update]. */
    fun matchesExact(installed: String, installedUpdate: String?, version: String, update: String): Boolean

    /**
     * Java runtimes (`oracle:jdk`, `oracle:jre`, `oracle:openjdk`): versions compare as `feature.interim.update.patch`
     * with the build ignored (`21.0.4+7` is `21.0.4`, `1.8.0_412` and `1.8.0` with `update412` are `8.0.412`). The
     * Oracle Critical Patch Updates name the last affected release of each feature release (`21.0.3` means 21.0.3 and
     * older 21 releases are affected), so an exact version matches the releases of the same feature release up to it;
     * a Java 8-style version with any update (`1.7.0:*`) matches the whole feature release.
     */
    object Java : VersionScheme {
        override fun compare(a: String, aUpdate: String?, b: String, bUpdate: String?): Int? {
            val left = javaVersionKey(a, aUpdate) ?: return null
            val right = javaVersionKey(b, bUpdate) ?: return null
            return compareJavaVersionKeys(left, right)
        }

        override fun matchesExact(installed: String, installedUpdate: String?, version: String, update: String): Boolean {
            val have = javaVersionKey(installed, installedUpdate) ?: return false
            val last = javaVersionKey(version, update) ?: return false
            if (have[0] != last[0]) return false
            val legacy = last[0] <= LAST_LEGACY_FEATURE
            if (legacy && update == Cpe.ANY) return true
            return compareJavaVersionKeys(have, last) <= 0
        }

        private const val LAST_LEGACY_FEATURE = 8
    }

    /**
     * Everything else: versions split into runs of digits (compared as numbers) and of other characters (compared as
     * text), separators (`.`, `-`, `_`, `+`) ignored; an exact version matches itself only.
     */
    object Generic : VersionScheme {
        override fun compare(a: String, aUpdate: String?, b: String, bUpdate: String?): Int? {
            val left = tokens(a)
            val right = tokens(b)
            for (i in 0 until maxOf(left.size, right.size)) {
                val x = left.getOrNull(i) ?: return -1
                val y = right.getOrNull(i) ?: return 1
                val xn = x.toBigIntegerOrNull()
                val yn = y.toBigIntegerOrNull()
                val c = when {
                    xn != null && yn != null -> xn.compareTo(yn)
                    xn != null -> 1
                    yn != null -> -1
                    else -> x.compareTo(y)
                }
                if (c != 0) return c
            }
            return 0
        }

        override fun matchesExact(installed: String, installedUpdate: String?, version: String, update: String): Boolean =
            compare(installed, null, version, null) == 0 &&
                (update == Cpe.ANY || installedUpdate == null || update.equals(installedUpdate, ignoreCase = true))

        private fun tokens(version: String): List<String> =
            Regex("""\d+|[^\d.\-_+]+""").findAll(version.lowercase()).map { it.value }.toList()
    }

    companion object {
        private val JAVA_PRODUCTS = setOf("a:oracle:jdk", "a:oracle:jre", "a:oracle:openjdk", "a:redhat:build_of_openjdk")

        /** The scheme of the CPE product `part:vendor:product`. */
        fun of(productKey: String): VersionScheme = if (productKey in JAVA_PRODUCTS) Java else Generic
    }
}
