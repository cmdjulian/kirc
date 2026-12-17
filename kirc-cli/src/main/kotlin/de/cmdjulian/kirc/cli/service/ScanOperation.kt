package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.nvd.NvdCache
import de.cmdjulian.kirc.cli.supplychain.nvd.NvdClient
import de.cmdjulian.kirc.cli.supplychain.nvd.NvdException
import de.cmdjulian.kirc.cli.supplychain.nvd.checkNvdCve
import de.cmdjulian.kirc.cli.supplychain.nvd.isNvdPackage
import de.cmdjulian.kirc.cli.supplychain.nvd.scanNvd
import de.cmdjulian.kirc.cli.supplychain.osv.CveCheckReport
import de.cmdjulian.kirc.cli.supplychain.osv.FINDING_ORDER
import de.cmdjulian.kirc.cli.supplychain.osv.OsvClient
import de.cmdjulian.kirc.cli.supplychain.osv.OsvNotFoundException
import de.cmdjulian.kirc.cli.supplychain.osv.OsvPackage
import de.cmdjulian.kirc.cli.supplychain.osv.ScanOptions
import de.cmdjulian.kirc.cli.supplychain.osv.ScanReport
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.UnscannedPackages
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilityFinding
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilitySources
import de.cmdjulian.kirc.cli.supplychain.osv.applyFilters
import de.cmdjulian.kirc.cli.supplychain.osv.countHiddenUnknown
import de.cmdjulian.kirc.cli.supplychain.osv.countSeverities
import de.cmdjulian.kirc.cli.supplychain.osv.cveVerdict
import de.cmdjulian.kirc.cli.supplychain.osv.mapPackages
import de.cmdjulian.kirc.cli.supplychain.osv.scanVulnerabilities
import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Path

/** The environment variable that points the OSV client at another OSV API (a mirror, or a fake in tests). */
internal const val OSV_URL_ENV = "KIRC_OSV_URL"

/** The environment variable that points the NVD client at another NVD CVE API endpoint (a mirror, or a fake in tests). */
internal const val NVD_URL_ENV = "KIRC_NVD_URL"

/** The environment variable with an NVD API key, which raises NVD's rate limit. */
internal const val NVD_API_KEY_ENV = "NVD_API_KEY"

/** The vulnerability databases `scan` asks (`--source`). */
internal enum class ScanSources(val id: String, val osv: Boolean, val nvd: Boolean) {
    /** OSV for the packages it has an ecosystem for, NVD for the packages with a CPE OSV does not cover (Java runtimes). */
    ALL("all", true, true),

    /** OSV only. */
    OSV("osv", true, false),

    /** NVD only. */
    NVD("nvd", false, true),
    ;

    /** The databases asked, see [VulnerabilitySources]. */
    val names: List<String> get() = listOfNotNull(VulnerabilitySources.OSV.takeIf { osv }, VulnerabilitySources.NVD.takeIf { nvd })

    companion object {
        /** The sources named [value] (`osv`, `nvd`, `all`), ignoring case. */
        fun parse(value: String): ScanSources = entries.firstOrNull { it.id.equals(value.trim(), ignoreCase = true) }
            ?: throw InvalidRequestException("unknown source '$value' (one of osv, nvd, all)")
    }
}

/**
 * Scans [image] for known vulnerabilities with OSV, using its SBOM (see [SbomRequest]; [generate] forces a generated
 * one). With [cve] only that vulnerability is checked: whether the image is affected, by which package, and the fixed
 * versions. [minSeverity], [fixableOnly] and [packageName] filter a full scan; [packageName] also narrows a [cve] check.
 * [osvUrl] replaces the public OSV API. [sources] selects the databases: OSV, and NVD for the packages with a CPE that
 * OSV does not cover (Java runtimes); [nvdUrl] replaces the public NVD API, [nvdApiKey] raises its rate limit, and
 * NVD answers are cached under [nvdCacheDir] for a day (none without it).
 */
@Suppress("LongParameterList") // what to scan, the filters and the two databases
internal data class ScanRequest(
    val image: String,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val generate: Boolean = false,
    val cve: String? = null,
    val minSeverity: Severity = Severity.UNKNOWN,
    val fixableOnly: Boolean = false,
    val packageName: String? = null,
    val osvUrl: String? = null,
    val sources: ScanSources = ScanSources.ALL,
    val nvdUrl: String? = null,
    val nvdApiKey: String? = null,
    val nvdCacheDir: Path? = null,
)

/** What `scan` found. */
internal sealed interface ScanResult {
    val image: String
    val platform: String

    /** The vulnerabilities of all (or the filtered) packages. */
    class Full(override val image: String, override val platform: String, val report: ScanReport) : ScanResult

    /** The verdict for one vulnerability id. */
    class Cve(override val image: String, override val platform: String, val report: CveCheckReport, val source: ScanSource) : ScanResult
}

/** The OSV API base URL of [raw] (an `http(s)` URL), the public API for null. */
internal fun osvBaseUrl(raw: String?): URI = apiUrl(raw, "OSV", OsvClient.DEFAULT_BASE_URL)

/** The NVD CVE API URL of [raw] (an `http(s)` URL), the public API for null. */
internal fun nvdBaseUrl(raw: String?): URI = apiUrl(raw, "NVD", NvdClient.DEFAULT_BASE_URL)

@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
private fun apiUrl(raw: String?, name: String, default: URI): URI {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return default
    val uri = try {
        URI(value)
    } catch (e: URISyntaxException) {
        throw InvalidRequestException("invalid $name URL '$value': ${e.message}")
    }
    if (uri.scheme != "http" && uri.scheme != "https") throw InvalidRequestException("the $name URL must be http or https, got '$value'")
    return uri
}

/** Scans the image of [request]. */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
internal suspend fun scanImage(request: ScanRequest, progress: OperationProgress = OperationProgress.None): ScanResult {
    val cve = request.cve?.trim()
    if (cve != null && cve.isEmpty()) throw InvalidRequestException("--cve must not be empty")
    if (cve != null && (request.minSeverity != Severity.UNKNOWN || request.fixableOnly)) {
        throw InvalidRequestException("--severity and --fixable filter a full scan; they do not apply to --cve")
    }
    val packageName = request.packageName?.trim()
    if (packageName != null && packageName.isEmpty()) throw InvalidRequestException("--package must not be empty")
    val baseUrl = osvBaseUrl(request.osvUrl)
    val nvdUrl = nvdBaseUrl(request.nvdUrl)
    progress.step("Resolving ${displayLocation(request.image)}")
    return openImage(request.image, request.platform, request.access).use { image ->
        runInterruptibly {
            val (document, source) = sbomOf(image, request.generate, progress)
            val osv = if (request.sources.osv) OsvClient(baseUrl) else null
            val nvd = if (request.sources.nvd) NvdClient(nvdUrl, request.nvdApiKey, request.nvdCacheDir?.let(::NvdCache)) else null
            try {
                if (cve != null) {
                    val packages = packageName?.let { name -> document.packages.filter { it.isNamed(name) } } ?: document.packages
                    ScanResult.Cve(image.name, image.platform, checkCve(osv, nvd, cve, packages, document.os, progress), source)
                } else {
                    val options = ScanOptions(request.minSeverity, request.fixableOnly, packageName)
                    val report = scanWithSources(osv, nvd, document.packages, document.os, source, options, progress)
                    ScanResult.Full(image.name, image.platform, report.copy(notes = document.notes + report.notes))
                }
            } finally {
                osv?.close()
                nvd?.close()
            }
        }
    }
}

/**
 * Scans [packages] with the given databases: NVD for the packages it is asked about ([isNvdPackage]), OSV for the
 * others ([scanVulnerabilities]). The findings of both are filtered by [options] and sorted together; the packages
 * neither database was asked about are counted in [ScanReport.unscanned] with the reason.
 */
@Suppress("LongParameterList") // the two databases, what to scan and how
internal fun scanWithSources(
    osv: OsvClient?,
    nvd: NvdClient?,
    packages: List<SbomPackage>,
    os: OsRelease?,
    source: ScanSource,
    options: ScanOptions = ScanOptions(),
    progress: OperationProgress = OperationProgress.None,
): ScanReport {
    val notes = ArrayList<String>()
    val selected = options.packageName?.let { name ->
        packages.filter { it.isNamed(name) }.also { if (it.isEmpty()) notes += "no package named '$name' in the SBOM" }
    } ?: packages
    val (nvdPackages, others) = if (nvd != null) selected.partition { isNvdPackage(it, os) } else emptyList<SbomPackage>() to selected
    val unfiltered = options.copy(packageName = null)
    val osvReport = osv?.let { scanVulnerabilities(it, others, os, source, unfiltered, progress = progress) }
    val nvdResult = nvd?.let { scanNvd(it, nvdPackages, progress) }
    val nvdFindings = nvdResult?.findings.orEmpty()
    val findings = (osvReport?.findings.orEmpty() + nvdFindings.mapNotNull { applyFilters(it, options) }).sortedWith(FINDING_ORDER)
    val failed = nvdResult?.failed.orEmpty().takeIf { it.isNotEmpty() }?.let { failedPackages ->
        UnscannedPackages(
            "NVD could not be asked, see the notes",
            failedPackages.size,
            failedPackages.take(5).map { listOfNotNull(it.name, it.version).joinToString("@") },
        )
    }
    val unscanned = (osvReport?.unscanned ?: unscannedWithoutOsv(others, os)) + listOfNotNull(failed)
    return ScanReport(
        source = source,
        os = os,
        counts = countSeverities(findings),
        findings = findings,
        scannedPackages = (osvReport?.scannedPackages ?: 0) + (nvdResult?.scanned ?: 0),
        unscannedPackages = unscanned.sumOf { it.count },
        unscanned = unscanned,
        filters = options.takeIf { it != ScanOptions() },
        notes = notes + osvReport?.notes.orEmpty() + nvdResult?.notes.orEmpty(),
        sources = listOfNotNull(VulnerabilitySources.OSV.takeIf { osv != null }, VulnerabilitySources.NVD.takeIf { nvd != null }),
        hiddenUnknown = (osvReport?.hiddenUnknown ?: 0) + countHiddenUnknown(nvdFindings, options),
    )
}

/** The packages of an NVD-only scan that were not scanned: those OSV covers, and the others with OSV's reason. */
private fun unscannedWithoutOsv(packages: List<SbomPackage>, os: OsRelease?): List<UnscannedPackages> {
    val (mapped, skipped) = mapPackages(packages, os)
    val reasons = mapped.values.flatten().map { it to "OSV package, not scanned with --source nvd" } + skipped.map { it.pkg to it.reason }
    return reasons.groupBy({ it.second }, { it.first }).map { (reason, group) ->
        UnscannedPackages(reason, group.size, group.take(5).map { listOfNotNull(it.name, it.version).joinToString("@") })
    }.sortedByDescending { it.count }
}

/**
 * Checks the vulnerability [cve] with the given databases: OSV ([OsvClient.checkCve]) and, for a CVE id, NVD for the
 * packages it is asked about ([checkNvdCve]). The candidates of both make one report; it fails only when no database
 * asked knows the id.
 */
@Suppress("SwallowedException", "LongParameterList") // the failure carries the message; the two databases and what to check
private fun checkCve(
    osv: OsvClient?,
    nvd: NvdClient?,
    cve: String,
    packages: List<SbomPackage>,
    os: OsRelease?,
    progress: OperationProgress,
): CveCheckReport {
    progress.step("Checking $cve against ${packages.size} packages")
    val osvReport = osv?.let { client ->
        try {
            client.checkCve(cve, packages, os)
        } catch (e: OsvNotFoundException) {
            null
        }
    }
    val nvdPackages = packages.filter { isNvdPackage(it, os) }
    val nvdNotes = ArrayList<String>()
    val nvdCheck = if (nvd != null && nvdPackages.isNotEmpty() && cve.startsWith("CVE-", ignoreCase = true)) {
        try {
            checkNvdCve(nvd, cve, nvdPackages)
        } catch (e: NvdException) {
            nvdNotes += "NVD could not be asked about $cve: ${e.message}"
            null
        }
    } else {
        null
    }
    val record = nvdCheck?.record
    if (osv == null && nvdPackages.isEmpty()) {
        // --source nvd on an image without a package NVD is asked about
        return CveCheckReport(
            id = cve,
            notPresent = true,
            message = "$cve: not present in the image (no package NVD is asked about, such as a JDK)",
        )
    }
    if (osvReport == null && record == null) {
        val asked = listOfNotNull("OSV".takeIf { osv != null }, "NVD".takeIf { nvdCheck != null }).joinToString(" or ").ifEmpty { "NVD" }
        val hint = if (osv != null) "check the id; OSV knows CVE, GHSA and distribution ids" else "check the id, or scan with --source all"
        throw OperationFailedException(
            "$asked has no vulnerability with the id '$cve'${nvdNotes.joinToString("") { "\nnote: $it" }}\nhint: $hint",
        )
    }
    val nvdCandidates = nvdCheck?.candidates.orEmpty()
    val nvdProducts = nvdCheck?.products.orEmpty().map { OsvPackage(it, "NVD") }
    val base = osvReport ?: CveCheckReport(
        id = record!!.id,
        summary = record.description?.lineSequence()?.firstOrNull()?.take(MAX_SUMMARY),
        notPresent = true,
        message = "",
    )
    val candidates = base.candidates + nvdCandidates
    val affectedPackages = base.affectedPackages + nvdProducts
    val message = if (osvReport != null && nvdCandidates.isEmpty()) {
        osvReport.message
    } else {
        cveVerdict(base.id, affectedPackages, candidates, null, if (osvReport == null) "NVD" else "OSV or NVD")
    }
    return base.copy(
        summary = base.summary ?: record?.description?.lineSequence()?.firstOrNull()?.take(MAX_SUMMARY),
        affectedPackages = affectedPackages,
        candidates = candidates,
        notPresent = candidates.isEmpty(),
        message = message,
        notes = base.notes + nvdNotes,
    )
}

private const val MAX_SUMMARY = 300

private fun SbomPackage.isNamed(name: String): Boolean =
    listOfNotNull(this.name, sourceName, namespace?.let { "$it:${this.name}" }).any { it.equals(name, ignoreCase = true) }

/**
 * The findings of [report] at or above [failOn], which fail `scan --fail-on`. Findings of unknown severity fail it too:
 * nothing shows they stay below the threshold. [ScanReport.hiddenUnknown] counts the ones a severity filter left out.
 */
internal fun failingFindings(report: ScanReport, failOn: Severity): List<VulnerabilityFinding> =
    report.findings.filter { it.severity.atLeast(failOn) || it.severity == Severity.UNKNOWN }

/** How many findings fail `scan --fail-on` [failOn]: [failingFindings] plus the unknown ones the severity filter hid. */
internal fun failingCount(report: ScanReport, failOn: Severity): Int = failingFindings(report, failOn).size + report.hiddenUnknown

/** The verdict line of a failed `scan --fail-on` [failOn], `null` when the report passes. */
internal fun failVerdict(report: ScanReport, failOn: Severity): String? {
    val count = failingCount(report, failOn)
    if (count == 0) return null
    val unknown = report.findings.count { it.severity == Severity.UNKNOWN && !it.severity.atLeast(failOn) } + report.hiddenUnknown
    val ofUnknown = if (unknown > 0) " ($unknown of unknown severity)" else ""
    return "${plural(count, "vulnerability", "vulnerabilities")} at or above ${failOn.label}$ofUnknown"
}

/** `1 package`, `2 packages`: [count] with the singular or plural noun. */
internal fun plural(count: Int, singular: String, plural: String = singular + "s"): String =
    "$count ${if (count == 1) singular else plural}"

/** The one-line summary of a full scan: the counts per severity, and the findings of unknown severity a filter hid. */
internal fun ScanReport.summaryLine(image: String): String {
    val c = counts
    val per = listOf("critical" to c.critical, "high" to c.high, "medium" to c.medium, "low" to c.low, "unknown" to c.unknown)
        .filter { it.second > 0 }
        .joinToString { "${it.second} ${it.first}" }
    val total = when {
        c.total > 0 -> "${plural(c.total, "vulnerability", "vulnerabilities")} ($per)"
        hiddenUnknown > 0 || filters != null -> "no vulnerabilities match the filters"
        else -> "no known vulnerabilities"
    }
    return "$image: $total in ${plural(scannedPackages, "scanned package")}" +
        (if (unscannedPackages > 0) ", $unscannedPackages not scannable" else "") +
        hiddenUnknownNote().let { if (it.isEmpty()) "" else ", $it" } +
        " (SBOM: ${source.kind})"
}

/** `3 of unknown severity not shown` when the severity filter hid findings of unknown severity, else empty. */
internal fun ScanReport.hiddenUnknownNote(): String =
    if (hiddenUnknown > 0) "$hiddenUnknown of unknown severity not shown (they may reach the --severity threshold)" else ""
