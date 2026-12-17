package de.cmdjulian.kirc.cli.supplychain.sbom

import kotlinx.serialization.Serializable

/** Raised for a document that is no SBOM kirc can read. */
internal class SbomFormatException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** The package types (purl types) of [SbomPackage.type]. */
internal object PackageTypes {
    const val APK = "apk"
    const val DEB = "deb"
    const val RPM = "rpm"
    const val MAVEN = "maven"
    const val NPM = "npm"
    const val PYPI = "pypi"
    const val GOLANG = "golang"
    const val CARGO = "cargo"
    const val GEM = "gem"
    const val NUGET = "nuget"
    const val COMPOSER = "composer"

    /** A Java runtime (JDK or JRE) installed from a tarball or image, found by its `release` file. */
    const val JDK = "jdk"

    /** A package without a purl type an SBOM named. */
    const val GENERIC = "generic"

    /** The types of operating system packages, whose vulnerabilities depend on the distribution. */
    val OS: Set<String> = setOf(APK, DEB, RPM)
}

/** One package of an SBOM, generated from an image's filesystem or read from an attached SBOM document. */
@Serializable
internal data class SbomPackage(
    /** The package name: the binary package of a distribution, the artifact id of a Maven package, `@scope/name` on npm. */
    val name: String,
    val version: String? = null,
    /** The ecosystem as a purl type, see [PackageTypes]. */
    val type: String,
    val purl: String? = null,
    /** License names or SPDX expressions as the package declares them. */
    val licenses: List<String> = emptyList(),
    /** The absolute image path the package was found at (its database, archive or binary), when known. */
    val location: String? = null,
    /** The Maven group id, or the namespace of another purl type. */
    val namespace: String? = null,
    val arch: String? = null,
    /** The source package of a distribution package (Debian `Source:`, Alpine `o:`, the rpm's source rpm). */
    val sourceName: String? = null,
    /** The source package's version where it differs from [version]. */
    val sourceVersion: String? = null,
    /** The index of the layer that wrote the file the package was found in (0 is the base layer), when generated. */
    val layerIndex: Int? = null,
    val layerDigest: String? = null,
    /** Who built the package, when the SBOM says so, e.g. `Eclipse Adoptium Temurin` for a JDK. */
    val supplier: String? = null,
    /** The flavor of the package where one name covers several, e.g. `JDK` or `JRE` for a Java runtime. */
    val variant: String? = null,
    /** The CPE 2.3 names of the package (most specific first), for vulnerability databases keyed by CPE such as NVD. */
    val cpes: List<String> = emptyList(),
)

/** The operating system of an image, from `/etc/os-release` (`ID`, `VERSION_ID`, `PRETTY_NAME`). */
@Serializable
internal data class OsRelease(val id: String, val versionId: String? = null, val prettyName: String? = null)

/** An SBOM in kirc's common model, generated or parsed. */
@Serializable
internal data class SbomDocument(
    /** `generated`, or the parsed format with its version, e.g. `spdx-2.3`, `cyclonedx-1.6`. */
    val format: String,
    /** What the SBOM describes or where it came from, e.g. an image reference or an attestation digest. */
    val source: String,
    val packages: List<SbomPackage>,
    val os: OsRelease? = null,
    /** What could not be read or was left out (unsupported databases, caps), so an empty list is never a silent guess. */
    val notes: List<String> = emptyList(),
)

/** The packages of an SBOM matching a [findPackages] query. */
@Serializable
internal data class PackageSearchResult(
    val query: String,
    /** The packages whose name (or source package name) equals the query, ignoring case. */
    val exact: List<SbomPackage>,
    /** The other packages whose name or purl contains the query, ignoring case. */
    val partial: List<SbomPackage>,
)

/**
 * Finds the packages of [document] named like [query], ignoring case: exact matches of the name, the source package
 * name or `group:artifact` first, then the packages whose name or purl contains the query, at most [maxResults] in all.
 */
internal fun findPackages(document: SbomDocument, query: String, maxResults: Int = 200): PackageSearchResult {
    val wanted = query.trim().lowercase()
    require(wanted.isNotEmpty()) { "query must not be empty" }
    val exact = ArrayList<SbomPackage>()
    val partial = ArrayList<SbomPackage>()
    for (pkg in document.packages) {
        val names = listOfNotNull(pkg.name, pkg.sourceName, pkg.namespace?.let { "$it:${pkg.name}" }).map { it.lowercase() }
        when {
            wanted in names -> exact += pkg

            names.any { wanted in it } || pkg.purl?.lowercase()?.contains(wanted) == true -> partial += pkg

            // a Java runtime is named openjdk, jdk, jre or graalvm: "java" and "jdk" find each of them
            pkg.type == PackageTypes.JDK && wanted in JAVA_RUNTIME_ALIASES -> partial += pkg
        }
    }
    val exactShown = exact.take(maxResults)
    return PackageSearchResult(query, exactShown, partial.take(maxResults - exactShown.size))
}

/**
 * The packages of [document] as one compact line each, sorted by type and name, for agents and terminals:
 * `type name version [location]` (the purl only where it adds a namespace or qualifiers is left to the JSON forms).
 */
internal fun compactPackageList(document: SbomDocument): String = buildString {
    document.os?.let { append("os: ").append(it.prettyName ?: listOfNotNull(it.id, it.versionId).joinToString(" ")).append('\n') }
    for (pkg in document.packages.sortedWith(compareBy({ it.type }, { it.namespace.orEmpty() }, { it.name }, { it.version.orEmpty() }))) {
        append(pkg.compactLine()).append('\n')
    }
    for (note in document.notes) append("note: ").append(note).append('\n')
}

/** The names a query for a Java runtime may use besides the package's own (`openjdk`, `jdk`, `jre`, `graalvm`). */
private val JAVA_RUNTIME_ALIASES = setOf("java", "jdk", "jre", "openjdk")

/**
 * The package as one line, `type name version (supplier variant) location`, e.g.
 * `jdk openjdk 21.0.4+7 (Eclipse Adoptium Temurin JRE) /opt/java/openjdk` or `maven org.slf4j:slf4j-api 2.0.16 /app.jar`;
 * the parts that are unknown are left out.
 */
internal fun SbomPackage.compactLine(): String = buildString {
    append(type).append(' ')
    namespace?.let { append(it).append(if (type == PackageTypes.MAVEN) ':' else '/') }
    append(name).append(' ').append(version ?: "?")
    val details = listOfNotNull(supplier, variant).joinToString(" ")
    if (details.isNotEmpty()) append(" (").append(details).append(')')
    location?.let { append(' ').append(it) }
}
