package de.cmdjulian.kirc.cli.supplychain.osv

import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.PackageTypes
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import de.cmdjulian.kirc.cli.supplychain.sbom.normalizePythonName
import de.cmdjulian.kirc.cli.supplychain.sbom.osFromPurls

/**
 * Maps [pkg] to OSV's package name, ecosystem and version. OS packages take the distribution from [os] (or from their
 * purl's distro qualifiers without one): Alpine `Alpine:v<major.minor>`, Wolfi, Chainguard, Debian `Debian:<major>`,
 * Ubuntu `Ubuntu:<version>[:LTS]`, Red Hat (`Red Hat`, matching all its products), AlmaLinux and Rocky Linux
 * `<name>:<major>`, Azure Linux `Azure Linux:<major>`, openSUSE Leap `openSUSE:Leap <version>`. Debian, Ubuntu and
 * Alpine records name source packages, so their source name and version are asked about. Language packages map to npm,
 * PyPI, Maven (`group:artifact`), Go (the standard library as `stdlib` without the `go` prefix), crates.io, RubyGems,
 * NuGet and Packagist. Everything else is [OsvMapping.Unmapped] with the reason.
 */
internal fun osvMapping(pkg: SbomPackage, os: OsRelease?): OsvMapping {
    val version = pkg.version?.takeIf { it.isNotEmpty() } ?: return OsvMapping.Unmapped("no version")
    if (pkg.type in PackageTypes.OS) return distroMapping(pkg, version, os ?: osFromPurls(listOf(pkg)))
    val ecosystem = when (pkg.type) {
        PackageTypes.NPM -> "npm"
        PackageTypes.PYPI -> "PyPI"
        PackageTypes.MAVEN -> "Maven"
        PackageTypes.GOLANG -> "Go"
        PackageTypes.CARGO -> "crates.io"
        PackageTypes.GEM -> "RubyGems"
        PackageTypes.NUGET -> "NuGet"
        PackageTypes.COMPOSER -> "Packagist"
        PackageTypes.JDK -> return OsvMapping.Unmapped(JAVA_RUNTIME_UNMAPPED)
        else -> return OsvMapping.Unmapped("unknown ecosystem '${pkg.type}'")
    }
    val name = when (pkg.type) {
        PackageTypes.MAVEN -> pkg.namespace?.let { "$it:${pkg.name}" } ?: return OsvMapping.Unmapped("Maven package without a group id")
        PackageTypes.PYPI -> normalizePythonName(pkg.name)
        else -> pkg.name
    }
    val osvVersion = when {
        pkg.type != PackageTypes.GOLANG -> version
        version == "(devel)" -> return OsvMapping.Unmapped("Go module built from a local checkout (devel)")
        pkg.name == "stdlib" -> version.removePrefix("go")
        else -> version
    }
    return OsvMapping.Mapped(OsvPackage(name, ecosystem), osvVersion)
}

/** Why OSV is not asked about Java runtimes. */
internal const val JAVA_RUNTIME_UNMAPPED = "Java runtime: OSV tracks no JDK builds, NVD does (--source nvd or all)"

/** How a package of the SBOM is asked about at OSV, or why it cannot be. */
internal sealed interface OsvMapping {
    /** Ask about [pkg] at [version]. */
    data class Mapped(
        val pkg: OsvPackage,
        val version: String,
        /**
         * For an ecosystem that spans releases (`Red Hat`): the prefix the ecosystem of an affected entry must have to
         * concern this image, e.g. `Red Hat:enterprise_linux:9:` (RHEL 10 or other products' records are ignored).
         */
        val affectedEcosystemPrefix: String? = null,
    ) : OsvMapping {
        /** The affected entries of [vuln] for this package (its ecosystem, or the release of [affectedEcosystemPrefix]). */
        fun affectedEntries(vuln: OsvVulnerability): List<OsvAffected> {
            val named = vuln.affected.filter { a -> a.pkg?.let { sameOsvPackage(it, pkg) } == true }
            val prefix = affectedEcosystemPrefix
            if (prefix != null) return named.filter { it.pkg!!.ecosystem.startsWith(prefix, ignoreCase = true) }
            return named.filter { it.pkg!!.ecosystem.equals(pkg.ecosystem, ignoreCase = true) }.ifEmpty { named }
        }

        /** Whether [vuln] concerns this package's release (always, unless [affectedEcosystemPrefix] excludes it). */
        fun isRelevant(vuln: OsvVulnerability): Boolean = affectedEcosystemPrefix == null || affectedEntries(vuln).isNotEmpty()

        /** The versions [vuln] lists as fixed for this package. */
        fun fixedVersions(vuln: OsvVulnerability): List<String> =
            affectedEntries(vuln).flatMap { a -> a.ranges.flatMap { r -> r.events.mapNotNull { it.fixed } } }.distinct()
    }

    /** OSV cannot be asked about the package. */
    data class Unmapped(val reason: String) : OsvMapping
}

private fun distroMapping(pkg: SbomPackage, version: String, os: OsRelease?): OsvMapping {
    if (os == null) return OsvMapping.Unmapped("${pkg.type} package of an unknown distribution (no os-release)")
    val expectedType = when (os.id) {
        "alpine", "wolfi", "chainguard" -> PackageTypes.APK
        "debian", "ubuntu" -> PackageTypes.DEB
        "rhel", "almalinux", "rocky", "azurelinux", "opensuse-leap" -> PackageTypes.RPM
        else -> return OsvMapping.Unmapped("OSV has no ecosystem for the distribution '${os.id}'")
    }
    val ecosystem = distroEcosystem(os) ?: return OsvMapping.Unmapped("the version '${os.versionId}' of ${os.id} has no OSV ecosystem")
    if (pkg.type != expectedType) return OsvMapping.Unmapped("${pkg.type} package on ${os.id}, which OSV tracks as ${expectedType}s")
    // Debian, Ubuntu and Alpine advisories name source packages (openssl, not libssl3)
    val bySource = pkg.type != PackageTypes.RPM
    val name = if (bySource) pkg.sourceName ?: pkg.name else pkg.name
    val osvVersion = if (bySource) pkg.sourceVersion ?: version else version
    // "Red Hat" matches every product and release; the affected entries name the release
    val prefix = os.versionId?.substringBefore('.')?.takeIf { os.id == "rhel" && it.isNotEmpty() }?.let { "Red Hat:enterprise_linux:$it:" }
    return OsvMapping.Mapped(OsvPackage(name, ecosystem), osvVersion, prefix)
}

/** The OSV ecosystem of a supported distribution release, or null when its version does not name one. */
private fun distroEcosystem(os: OsRelease): String? {
    val versionId = os.versionId.orEmpty()
    val major = versionId.substringBefore('.').takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    return when (os.id) {
        "alpine" -> versionId.split('.').takeIf { it.size >= 2 && it[0].isNotEmpty() }?.let { "Alpine:v${it[0]}.${it[1]}" }
        "wolfi" -> "Wolfi"
        "chainguard" -> "Chainguard"
        "debian" -> major?.let { "Debian:$it" }
        "ubuntu" -> versionId.takeIf { it.isNotEmpty() }?.let { "Ubuntu:$it" + if (isUbuntuLts(os)) ":LTS" else "" }
        "rhel" -> "Red Hat"
        "almalinux" -> major?.let { "AlmaLinux:$it" }
        "rocky" -> major?.let { "Rocky Linux:$it" }
        "azurelinux" -> major?.let { "Azure Linux:$it" }
        "opensuse-leap" -> versionId.takeIf { it.isNotEmpty() }?.let { "openSUSE:Leap $it" }
        else -> null
    }
}

/** Ubuntu LTS releases: `PRETTY_NAME` says so, or an even year's April release (22.04, 24.04). */
private fun isUbuntuLts(os: OsRelease): Boolean {
    if (os.prettyName?.contains("LTS") == true) return true
    val (year, month) = (os.versionId ?: return false).split('.').let { it.getOrNull(0)?.toIntOrNull() to it.getOrNull(1) }
    return year != null && year % 2 == 0 && month == "04"
}

/** The ecosystem without its release (`Alpine` for `Alpine:v3.20`), as OSV's affected packages are compared. */
internal fun ecosystemFamily(ecosystem: String): String = ecosystem.substringBefore(':').lowercase()

/**
 * The id prefixes of OSV records that may carry the affected packages of a CVE for an ecosystem family: distribution
 * advisories (AlmaLinux, Rocky, Red Hat, Chainguard) and language databases (GitHub, Go, PyPA, RustSec).
 */
internal fun relatedIdPrefixes(family: String): List<String> = when (family) {
    "almalinux" -> listOf("ALSA-", "ALBA-", "ALEA-")
    "rocky linux" -> listOf("RLSA-", "RXSA-")
    "red hat" -> listOf("RHSA-", "RHBA-", "RHEA-")
    "wolfi", "chainguard" -> listOf("CGA-")
    "azure linux" -> listOf("AZL-")
    "opensuse" -> listOf("openSUSE-", "SUSE-")
    "go" -> listOf("GO-", "GHSA-")
    "pypi" -> listOf("PYSEC-", "GHSA-")
    "crates.io" -> listOf("RUSTSEC-", "GHSA-")
    "npm", "maven", "rubygems", "nuget", "packagist" -> listOf("GHSA-")
    else -> emptyList()
}

/** The OSV ids derived from a CVE id for an ecosystem family (`ALPINE-CVE-...`, `DEBIAN-CVE-...`, `UBUNTU-CVE-...`). */
internal fun derivedIds(cveId: String, family: String): List<String> {
    if (!cveId.startsWith("CVE-", ignoreCase = true)) return emptyList()
    val cve = cveId.uppercase()
    return when (family) {
        "alpine" -> listOf("ALPINE-$cve")
        "debian" -> listOf("DEBIAN-$cve")
        "ubuntu" -> listOf("UBUNTU-$cve")
        else -> emptyList()
    }
}
