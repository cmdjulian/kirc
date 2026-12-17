package de.cmdjulian.kirc.cli.supplychain.nvd

import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.supplychain.osv.AffectedPackage
import de.cmdjulian.kirc.cli.supplychain.osv.CveCandidate
import de.cmdjulian.kirc.cli.supplychain.osv.OsvMapping
import de.cmdjulian.kirc.cli.supplychain.osv.OsvPackage
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilityFinding
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilitySources
import de.cmdjulian.kirc.cli.supplychain.osv.osvMapping
import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.PackageTypes
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage

/** The package types NVD is asked about (when they have a CPE and OSV has no ecosystem for them): Java runtimes. */
internal val NVD_PACKAGE_TYPES: Set<String> = setOf(PackageTypes.JDK)

/**
 * Whether NVD is asked about [pkg]: a package of [NVD_PACKAGE_TYPES] with a version and a CPE that OSV cannot be asked
 * about (with the release of [os]). Packages OSV covers are never asked about twice.
 */
internal fun isNvdPackage(pkg: SbomPackage, os: OsRelease?): Boolean = pkg.type in NVD_PACKAGE_TYPES &&
    !pkg.version.isNullOrEmpty() && pkg.cpes.any { Cpe.parse(it) != null } && osvMapping(pkg, os) is OsvMapping.Unmapped

/** What [scanNvd] found. */
internal class NvdScanResult(
    /** One finding per CVE with the packages it affects, unfiltered. */
    val findings: List<VulnerabilityFinding>,
    /** The packages NVD answered for (for at least one of their CPE products). */
    val scanned: Int,
    /** The products NVD could not be asked about and why. */
    val notes: List<String>,
    /** The packages NVD answered for none of their CPE products. */
    val failed: List<SbomPackage> = emptyList(),
)

/**
 * Scans [packages] (see [isNvdPackage]) with NVD: one query per CPE product of their CPEs (`virtualMatchString` of the
 * product without a version, all versions in one answer that [client] caches), then every CVE's configurations are
 * matched against each package's CPEs and version ([matchCve]). A CVE matched through several CPEs of a package
 * (`oracle:openjdk` and `oracle:jdk`) is one finding. A product NVD cannot be asked about (rate limit, network) leaves
 * a note, not a failure.
 */
internal fun scanNvd(client: NvdClient, packages: List<SbomPackage>, progress: OperationProgress = OperationProgress.None): NvdScanResult {
    val notes = ArrayList<String>()
    val products = packages.flatMap { pkg -> pkg.cpes.mapNotNull(Cpe::parse) }.map { it.productMatchString }.distinct()
    if (packages.isEmpty() || products.isEmpty()) return NvdScanResult(emptyList(), 0, notes)
    progress.step("Querying NVD for ${plural(packages.size, "package")}")
    val cvesByProduct = HashMap<String, List<NvdCve>>()
    for ((done, product) in products.withIndex()) {
        try {
            cvesByProduct[product] = client.cvesFor(product)
        } catch (e: NvdException) {
            notes += "NVD was not asked about ${product.removePrefix("cpe:2.3:")}: ${e.message}"
        }
        progress.advance(done + 1, products.size)
    }
    val records = LinkedHashMap<String, NvdCve>()
    val affected = LinkedHashMap<String, MutableList<AffectedPackage>>()
    for (pkg in packages) {
        val version = pkg.version ?: continue
        val matched = HashMap<String, CpeMatchResult>()
        for (cpe in pkg.cpes.mapNotNull(Cpe::parse)) {
            for (cve in cvesByProduct[cpe.productMatchString].orEmpty()) {
                val match = matchCve(cve, cpe, version) ?: continue
                records.putIfAbsent(cve.id, cve)
                // the CPE that names a fixed version speaks for the package
                matched.merge(cve.id, match) { old, new -> if (old.fixedIn == null && new.fixedIn != null) new else old }
            }
        }
        for ((id, match) in matched) affected.getOrPut(id) { ArrayList() } += affectedPackage(pkg, version, match)
    }
    val findings = affected.map { (id, owners) -> nvdFinding(records.getValue(id), owners) }
    val failed = packages.filter { pkg -> pkg.cpes.mapNotNull(Cpe::parse).none { it.productMatchString in cvesByProduct } }
    return NvdScanResult(findings, packages.size - failed.size, notes, failed)
}

private fun affectedPackage(pkg: SbomPackage, version: String, match: CpeMatchResult) = AffectedPackage(
    name = pkg.namespace?.let { "$it:${pkg.name}" } ?: pkg.name,
    version = version,
    ecosystem = pkg.type,
    purl = pkg.purl,
    location = pkg.location,
    layerIndex = pkg.layerIndex,
    layerDigest = pkg.layerDigest,
    fixedVersions = listOfNotNull(match.fixedIn),
    cpe = match.criteria,
)

/** The finding of the NVD record [cve] for the [packages] it affects. */
internal fun nvdFinding(cve: NvdCve, packages: List<AffectedPackage>): VulnerabilityFinding {
    val rating = rateNvdSeverity(cve)
    return VulnerabilityFinding(
        id = cve.id,
        severity = rating.severity,
        score = rating.score,
        vector = rating.vector,
        summary = cve.description?.lineSequence()?.firstOrNull()?.take(MAX_SUMMARY),
        published = cve.published,
        modified = cve.lastModified,
        packages = packages,
        source = VulnerabilitySources.NVD,
    )
}

private const val MAX_SUMMARY = 300

/** The result of [checkNvdCve]. */
internal class NvdCveCheck(
    /** The NVD record, null when NVD has no CVE with the id. */
    val record: NvdCve?,
    /** The packages whose CPE product the record names, each with its verdict. */
    val candidates: List<CveCandidate>,
    /** The CPE products (`vendor:product`) the record lists as vulnerable. */
    val products: List<String>,
)

/**
 * Checks whether [packages] (see [isNvdPackage]) are affected by the CVE [id] with NVD (`cveId`): every package with
 * a CPE of a product the record names is a candidate, affected when one of its CPEs matches ([matchCve]).
 */
internal fun checkNvdCve(client: NvdClient, id: String, packages: List<SbomPackage>): NvdCveCheck {
    val record = client.cve(id) ?: return NvdCveCheck(null, emptyList(), emptyList())
    val products = record.configurations.flatMap { c -> c.nodes.flatMap { n -> n.cpeMatch } }
        .filter { it.vulnerable }
        .mapNotNull { Cpe.parse(it.criteria)?.productKey }
        .distinct()
    val candidates = packages.mapNotNull { pkg ->
        val version = pkg.version ?: return@mapNotNull null
        val cpes = pkg.cpes.mapNotNull(Cpe::parse).filter { it.productKey in products }
        if (cpes.isEmpty()) return@mapNotNull null
        val matches = cpes.mapNotNull { matchCve(record, it, version) }
        CveCandidate(
            pkg = pkg,
            queried = OsvPackage(cpes.first().productKey.substringAfter(':'), "NVD"),
            version = version,
            affected = matches.isNotEmpty(),
            matchedIds = if (matches.isEmpty()) emptyList() else listOf(record.id),
            fixedVersions = matches.mapNotNull { it.fixedIn }.distinct(),
            source = VulnerabilitySources.NVD,
        )
    }
    return NvdCveCheck(record, candidates, products.map { it.substringAfter(':') })
}
