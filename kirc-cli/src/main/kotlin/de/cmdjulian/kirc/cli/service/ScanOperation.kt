package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.StepProgress
import de.cmdjulian.kirc.cli.supplychain.osv.CveCheckReport
import de.cmdjulian.kirc.cli.supplychain.osv.OsvClient
import de.cmdjulian.kirc.cli.supplychain.osv.OsvNotFoundException
import de.cmdjulian.kirc.cli.supplychain.osv.ScanOptions
import de.cmdjulian.kirc.cli.supplychain.osv.ScanReport
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilityFinding
import de.cmdjulian.kirc.cli.supplychain.osv.scanVulnerabilities
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import java.net.URI
import java.net.URISyntaxException

/** The environment variable that points the OSV client at another OSV API (a mirror, or a fake in tests). */
internal const val OSV_URL_ENV = "KIRC_OSV_URL"

/**
 * Scans [image] for known vulnerabilities with OSV, using its SBOM (see [SbomRequest]; [generate] forces a generated
 * one). With [cve] only that vulnerability is checked: whether the image is affected, by which package, and the fixed
 * versions. [minSeverity], [fixableOnly] and [packageName] filter a full scan; [packageName] also narrows a [cve] check.
 * [osvUrl] replaces the public OSV API.
 */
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
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
internal fun osvBaseUrl(raw: String?): URI {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return OsvClient.DEFAULT_BASE_URL
    val uri = try {
        URI(value)
    } catch (e: URISyntaxException) {
        throw InvalidRequestException("invalid OSV URL '$value': ${e.message}")
    }
    if (uri.scheme != "http" && uri.scheme != "https") throw InvalidRequestException("the OSV URL must be http or https, got '$value'")
    return uri
}

/** Scans the image of [request]. */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
internal suspend fun scanImage(request: ScanRequest, progress: StepProgress = StepProgress.None): ScanResult {
    val cve = request.cve?.trim()
    if (cve != null && cve.isEmpty()) throw InvalidRequestException("--cve must not be empty")
    if (cve != null && (request.minSeverity != Severity.UNKNOWN || request.fixableOnly)) {
        throw InvalidRequestException("--severity and --fixable filter a full scan; they do not apply to --cve")
    }
    val packageName = request.packageName?.trim()
    if (packageName != null && packageName.isEmpty()) throw InvalidRequestException("--package must not be empty")
    val baseUrl = osvBaseUrl(request.osvUrl)
    progress.step("Resolving ${displayLocation(request.image)}")
    return openImage(request.image, request.platform, request.access).use { image ->
        runInterruptibly {
            val (document, source) = sbomOf(image, request.generate, progress)
            OsvClient(baseUrl).use { client ->
                if (cve != null) {
                    val packages = packageName?.let { name -> document.packages.filter { it.isNamed(name) } } ?: document.packages
                    progress.step("Checking $cve against ${packages.size} packages")
                    val report = try {
                        client.checkCve(cve, packages, document.os)
                    } catch (e: OsvNotFoundException) {
                        throw OperationFailedException("${e.message}\nhint: check the id; OSV knows CVE, GHSA and distribution ids")
                    }
                    ScanResult.Cve(image.name, image.platform, report, source)
                } else {
                    val options = ScanOptions(request.minSeverity, request.fixableOnly, packageName)
                    val report = scanVulnerabilities(client, document.packages, document.os, source, options, progress = progress)
                    ScanResult.Full(image.name, image.platform, report.copy(notes = document.notes + report.notes))
                }
            }
        }
    }
}

private fun SbomPackage.isNamed(name: String): Boolean =
    listOfNotNull(this.name, sourceName, namespace?.let { "$it:${this.name}" }).any { it.equals(name, ignoreCase = true) }

/** The findings of [report] at or above [failOn], which fail `scan --fail-on`. */
internal fun failingFindings(report: ScanReport, failOn: Severity): List<VulnerabilityFinding> =
    report.findings.filter { it.severity.atLeast(failOn) }

/** The one-line summary of a full scan: the counts per severity. */
internal fun ScanReport.summaryLine(image: String): String {
    val c = counts
    val per = listOf("critical" to c.critical, "high" to c.high, "medium" to c.medium, "low" to c.low, "unknown" to c.unknown)
        .filter { it.second > 0 }
        .joinToString { "${it.second} ${it.first}" }
    val total = if (c.total == 0) "no known vulnerabilities" else "${c.total} vulnerabilities ($per)"
    return "$image: $total in $scannedPackages scanned packages" +
        (if (unscannedPackages > 0) ", $unscannedPackages not scannable" else "") +
        " (SBOM: ${source.kind})"
}
