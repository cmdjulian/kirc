package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.PackageTypes
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomDocument
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The packages of two images compared, as detected from their layers: package counts, the operating systems, and the
 * packages whose version changed, that were added or removed. A package is its type, namespace and name; one that is
 * installed in several versions (two jars of one artifact) changes by the versions only one image has.
 */
@Serializable
internal data class PackagesDiff(
    val packagesA: Int,
    val packagesB: Int,
    val osA: String? = null,
    val osB: String? = null,
    val changed: List<PackageChange> = emptyList(),
    val added: List<PackageVersion> = emptyList(),
    val removed: List<PackageVersion> = emptyList(),
    /** What the package detection could not read or capped, prefixed with the image (`A:`, `B:`). */
    val notes: List<String> = emptyList(),
)

/** A package in both images with other versions: [a] and [b] (several comma separated), and the [direction]. */
@Serializable
internal data class PackageChange(val type: String, val name: String, val a: String, val b: String, val direction: VersionChange)

/** A package version only one image has. */
@Serializable
internal data class PackageVersion(val type: String, val name: String, val version: String)

/** How a package version changed: up, down, or not decidable by comparing the versions. */
@Serializable
internal enum class VersionChange {
    @SerialName("upgraded")
    UPGRADED,

    @SerialName("downgraded")
    DOWNGRADED,

    @SerialName("changed")
    CHANGED,
}

/** Compares the packages of [a] and [b] (SBOMs generated from the layers of each image), sorted by name. */
internal fun diffPackages(a: SbomDocument, b: SbomDocument): PackagesDiff {
    val versionsA = versionsByPackage(a.packages)
    val versionsB = versionsByPackage(b.packages)
    val changed = ArrayList<PackageChange>()
    val added = ArrayList<PackageVersion>()
    val removed = ArrayList<PackageVersion>()
    for (key in (versionsA.keys + versionsB.keys).sortedWith(compareBy<PackageKey> { it.name.lowercase() }.thenBy { it.type })) {
        val inA = versionsA[key].orEmpty()
        val inB = versionsB[key].orEmpty()
        val onlyA = (inA - inB).sortedWith(::compareVersionsOrText)
        val onlyB = (inB - inA).sortedWith(::compareVersionsOrText)
        when {
            onlyA.isNotEmpty() && onlyB.isNotEmpty() ->
                changed += PackageChange(key.type, key.name, onlyA.joinToString(", "), onlyB.joinToString(", "), direction(onlyA, onlyB))

            onlyA.isNotEmpty() -> onlyA.mapTo(removed) { PackageVersion(key.type, key.name, it) }

            onlyB.isNotEmpty() -> onlyB.mapTo(added) { PackageVersion(key.type, key.name, it) }
        }
    }
    return PackagesDiff(
        packagesA = a.packages.size,
        packagesB = b.packages.size,
        osA = a.os?.let(::osName),
        osB = b.os?.let(::osName),
        changed = changed,
        added = added,
        removed = removed,
        notes = a.notes.map { "A: $it" } + b.notes.map { "B: $it" },
    )
}

/** The name of an operating system: its pretty name, else id and version. */
private fun osName(os: OsRelease): String =
    os.prettyName?.takeIf { it.isNotBlank() } ?: listOfNotNull(os.id, os.versionId).joinToString(" ")

/** Whether [type] is the package type of an operating system (apk, deb, rpm). */
internal fun isOsPackageType(type: String): Boolean = type in PackageTypes.OS

private data class PackageKey(val type: String, val name: String)

private fun versionsByPackage(packages: List<SbomPackage>): Map<PackageKey, Set<String>> {
    val result = HashMap<PackageKey, MutableSet<String>>()
    for (pkg in packages) {
        result.getOrPut(PackageKey(pkg.type, displayName(pkg))) { LinkedHashSet() } +=
            pkg.version.orEmpty().ifEmpty { "?" }
    }
    return result
}

/** `group:artifact` for Maven, `namespace/name` for the other namespaced types (Go modules, npm scopes), else the name. */
private fun displayName(pkg: SbomPackage): String {
    val namespace = pkg.namespace?.takeIf { it.isNotEmpty() } ?: return pkg.name
    if (pkg.name.startsWith("$namespace/")) return pkg.name
    return if (pkg.type == PackageTypes.MAVEN) "$namespace:${pkg.name}" else "$namespace/${pkg.name}"
}

/** Upgraded when every version only A has is older than every version only B has, downgraded when newer. */
private fun direction(onlyA: List<String>, onlyB: List<String>): VersionChange {
    val comparisons = onlyA.flatMap { va -> onlyB.map { vb -> compareVersionsNaturally(va, vb) } }
    return when {
        comparisons.all { it != null && it < 0 } -> VersionChange.UPGRADED
        comparisons.all { it != null && it > 0 } -> VersionChange.DOWNGRADED
        else -> VersionChange.CHANGED
    }
}

private fun compareVersionsOrText(a: String, b: String): Int = compareVersionsNaturally(a, b)?.takeIf { it != 0 } ?: a.compareTo(b)

/**
 * Compares two versions naturally across ecosystems: an epoch (`2:1.0`) first, then runs of digits numerically and runs
 * of letters, separators (`.`, `-`, `_`, `+`) skipped. `~` sorts before anything (Debian), and pre-release qualifiers
 * (`alpha`, `beta`, `rc`, `snapshot`, ...) sort before the release they lead to, so `1.0-rc1` < `1.0` < `1.0.1` and
 * `2022f-r1` < `2023c-r0`. A leading `v` is ignored.
 *
 * `null` when the versions cannot be ordered: they first differ in two words that are no known qualifiers (commit
 * hashes, code names). Versions that differ only in trailing zero parts (`1.0` and `1.0.0`) compare equal.
 */
internal fun compareVersionsNaturally(a: String, b: String): Int? {
    if (a == b) return 0
    val (epochA, restA) = splitEpoch(a)
    val (epochB, restB) = splitEpoch(b)
    if (epochA != epochB) return epochA.compareTo(epochB)
    val tokensA = versionTokens(restA)
    val tokensB = versionTokens(restB)
    var i = 0
    while (i < tokensA.size && i < tokensB.size) {
        val result = compareTokens(tokensA[i], tokensB[i]) ?: return null
        if (result != 0) return result
        i++
    }
    return when {
        i < tokensA.size -> compareRest(tokensA.subList(i, tokensA.size))
        i < tokensB.size -> -compareRest(tokensB.subList(i, tokensB.size))
        else -> 0
    }
}

private sealed interface VersionToken {
    data class Number(val digits: String) : VersionToken

    data class Word(val text: String) : VersionToken

    data object Tilde : VersionToken
}

private fun splitEpoch(version: String): Pair<Long, String> {
    val colon = version.indexOf(':')
    if (colon > 0) version.substring(0, colon).toLongOrNull()?.let { return it to version.substring(colon + 1) }
    return 0L to version
}

private fun versionTokens(version: String): List<VersionToken> {
    val text = if (hasVersionPrefix(version)) version.substring(1) else version
    val tokens = ArrayList<VersionToken>()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c.isDigit() -> {
                val start = i
                while (i < text.length && text[i].isDigit()) i++
                tokens += VersionToken.Number(text.substring(start, i).trimStart('0'))
            }

            c.isLetter() -> {
                val start = i
                while (i < text.length && text[i].isLetter()) i++
                tokens += VersionToken.Word(text.substring(start, i).lowercase())
            }

            c == '~' -> {
                tokens += VersionToken.Tilde
                i++
            }

            else -> i++
        }
    }
    return tokens
}

/** Whether [version] starts with a `v` before its first digit (`v1.2`). */
private fun hasVersionPrefix(version: String): Boolean = version.length > 1 && version[0].lowercaseChar() == 'v' && version[1].isDigit()

/** The order of two tokens at the same position; `null` for two unknown words. */
private fun compareTokens(a: VersionToken, b: VersionToken): Int? {
    if (a == b) return 0
    return when {
        a is VersionToken.Tilde -> -1

        b is VersionToken.Tilde -> 1

        a is VersionToken.Number && b is VersionToken.Number -> compareNumbers(a.digits, b.digits)

        a is VersionToken.Word && b is VersionToken.Word -> compareWords(a.text, b.text)

        // a number against a word: a pre-release qualifier is older, any other word (a suffix like `1.0a`) too
        a is VersionToken.Number -> 1

        else -> -1
    }
}

private fun compareNumbers(a: String, b: String): Int = if (a.length != b.length) a.length.compareTo(b.length) else a.compareTo(b)

private fun compareWords(a: String, b: String): Int? {
    val rankA = QUALIFIERS[a]
    val rankB = QUALIFIERS[b]
    return when {
        rankA != null && rankB != null -> rankA.compareTo(rankB)

        // single letters are patch levels (`1.1.1k`, tzdata `2022f`), ordered alphabetically
        a.length == 1 && b.length == 1 -> a.compareTo(b)

        else -> null
    }
}

/** The order of a version with the extra [rest] tokens against the same version without them. */
private fun compareRest(rest: List<VersionToken>): Int {
    val first = rest.first()
    return when {
        first is VersionToken.Tilde -> -1
        first is VersionToken.Word && (QUALIFIERS[first.text] ?: RELEASE) < RELEASE -> -1
        rest.all { it is VersionToken.Number && it.digits.isEmpty() } -> 0
        else -> 1
    }
}

private const val RELEASE = 6

/** Qualifiers by their order around a release ([RELEASE]): pre-releases before it, service packs after it. */
private val QUALIFIERS: Map<String, Int> = mapOf(
    "dev" to 0,
    "alpha" to 1,
    "beta" to 2,
    "milestone" to 3,
    "rc" to 4,
    "cr" to 4,
    "pre" to 4,
    "preview" to 4,
    "snapshot" to 5,
    "final" to RELEASE,
    "ga" to RELEASE,
    "release" to RELEASE,
    "sp" to 7,
    "post" to 7,
    "patch" to 7,
)
