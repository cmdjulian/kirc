package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import de.cmdjulian.kirc.cli.service.NVD_API_KEY_ENV
import de.cmdjulian.kirc.cli.service.NVD_URL_ENV
import de.cmdjulian.kirc.cli.service.OSV_URL_ENV
import de.cmdjulian.kirc.cli.service.ScanRequest
import de.cmdjulian.kirc.cli.service.ScanResult
import de.cmdjulian.kirc.cli.service.ScanSources
import de.cmdjulian.kirc.cli.service.USER_CACHE_DIR_HELP
import de.cmdjulian.kirc.cli.service.failVerdict
import de.cmdjulian.kirc.cli.service.failingCount
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.service.scanImage
import de.cmdjulian.kirc.cli.service.summaryLine
import de.cmdjulian.kirc.cli.supplychain.nvd.NvdCache
import de.cmdjulian.kirc.cli.supplychain.osv.CompactJson
import de.cmdjulian.kirc.cli.supplychain.osv.ScanReport
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilitySources
import de.cmdjulian.kirc.cli.supplychain.osv.toJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Path

private const val SEVERITIES = "critical, high, medium, low"

/** `kirc scan`: the known vulnerabilities of an image's packages, from OSV and (for Java runtimes) NVD. */
internal class ScanCommand : CoreSuspendingCliktCommand(name = "scan") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("scan")
    private val cve: String? by option(
        "--cve",
        help = "Check one vulnerability (CVE, GHSA or distribution id): is the image affected, by which package, fixed in which version",
    )
    private val severity: Severity by option("--severity", help = "Only vulnerabilities at least this severe ($SEVERITIES)")
        .convert { parseSeverity(it) }
        .default(Severity.UNKNOWN, defaultForHelp = "all")
    private val fixable: Boolean by option("--fixable", help = "Only vulnerabilities with a fixed version").flag()
    private val packageName: String? by option("--package", help = "Only the packages with this name, e.g. openssl")
    private val failOn: Severity? by option(
        "--fail-on",
        help = "Exit with status 1 if a vulnerability at least this severe ($SEVERITIES), or one of unknown severity, is found, " +
            "for CI gates",
    ).convert { parseSeverity(it) }
    private val source: ScanSources by option(
        "--source",
        help = "The vulnerability databases: osv, nvd (packages with a CPE OSV does not cover, such as Java runtimes) or all",
    ).choice(ScanSources.entries.associateBy { it.id }).default(ScanSources.ALL, defaultForHelp = "all")
    private val generate: Boolean by option("--generate", help = "Scan an SBOM generated from the layers, not the attached one").flag()
    private val jsonOutput: Boolean by option("--json", help = "Output the report as JSON").flag()
    private val plain: Boolean by option("--plain", help = "Output plain lines and a plain table instead of the rich view").flag()
    private val osvUrl: String? by option(
        "--osv-url",
        hidden = true,
        help = "Base URL of the OSV API (default: \$$OSV_URL_ENV or https://api.osv.dev)",
    )
    private val nvdUrl: String? by option(
        "--nvd-url",
        hidden = true,
        help = "URL of the NVD CVE API (default: \$$NVD_URL_ENV or https://services.nvd.nist.gov/rest/json/cves/2.0)",
    )
    private val nvdCacheDir: Path? by option(
        "--nvd-cache-dir",
        hidden = true,
        help = "Where NVD answers are cached for a day (default: nvd in $USER_CACHE_DIR_HELP)",
    ).convert { Path.of(it) }
    private val image: String by argument("IMAGE", help = "Image to scan")

    override fun help(context: Context): String =
        "Scan an image for known vulnerabilities (OSV; NVD for Java runtimes, \$$NVD_API_KEY_ENV raises its rate limit)."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        if (cve != null && failOn != null) throw UsageError("--fail-on applies to a full scan, not to --cve")
        val _ = platform.selectedPlatform()
        val request = ScanRequest(
            image = image,
            platform = platform.platforms.singleOrNull(),
            access = registryAccess(auth, tls, cache),
            generate = generate,
            cve = cve,
            minSeverity = severity,
            fixableOnly = fixable,
            packageName = packageName,
            // clikt-core reads no environment variables, so the override is read here
            osvUrl = osvUrl ?: System.getenv(OSV_URL_ENV),
            sources = source,
            nvdUrl = nvdUrl ?: System.getenv(NVD_URL_ENV),
            nvdApiKey = System.getenv(NVD_API_KEY_ENV),
            nvdCacheDir = nvdCacheDir ?: NvdCache.defaultDir(),
        )
        val global = globalConfig()
        val json = jsonOutput || global.json
        if (json && plain) throw UsageError("--json and --plain exclude each other")
        when (val result = progressView(silent = json || plain).track { usageErrors { scanImage(request, it) } }) {
            is ScanResult.Cve -> when {
                json -> println(CliJson.encodeToString(JsonObject.serializer(), cveJson(result)))
                plain -> printCve(result)
                else -> print(renderCve(result))
            }

            is ScanResult.Full -> {
                val threshold = failOn
                val failing = threshold?.let { failingCount(result.report, it) } ?: 0
                when {
                    json -> println(CliJson.encodeToString(JsonObject.serializer(), scanJson(result, threshold, failing)))
                    plain -> printReport(result.image, result.report)
                    else -> print(renderScan(result))
                }
                if (threshold == null || failing == 0) return
                // the JSON says it in failOn; the other views get the verdict on stderr
                if (!json) failVerdict(result.report, threshold)?.let { System.err.println("FAIL: $it") }
                throw ProgramResult(1)
            }
        }
    }
}

@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
private fun parseSeverity(value: String): Severity = try {
    Severity.parse(value)
} catch (e: IllegalArgumentException) {
    throw UsageError(e.message.orEmpty())
}

private fun printReport(image: String, report: ScanReport) {
    println("source: ${sanitizeForTerminal(describe(report.source))}")
    println(sanitizeForTerminal(report.summaryLine(image)))
    if (report.findings.isNotEmpty()) {
        val rows = report.findings.flatMap { finding ->
            finding.packages.map { pkg ->
                listOf(
                    finding.severity.label,
                    finding.id,
                    finding.score?.toString().orEmpty(),
                    pkg.name,
                    pkg.version,
                    pkg.fixedVersions.joinToString(" / ").ifEmpty { "-" },
                    finding.source,
                    finding.summary.orEmpty().take(SUMMARY_WIDTH),
                )
            }
        }
        printTable(listOf("SEVERITY", "ID", "SCORE", "PACKAGE", "VERSION", "FIXED IN", "SOURCE", "SUMMARY"), rows)
    }
    for (group in report.unscanned) println("not scanned: ${plural(group.count, "package")}: ${sanitizeForTerminal(group.reason)}")
    for (note in report.notes) println("note: ${sanitizeForTerminal(note)}")
}

private fun printCve(result: ScanResult.Cve) {
    val report = result.report
    println("source: ${sanitizeForTerminal(describe(result.source))}")
    println(sanitizeForTerminal(report.message))
    report.summary?.let { println("summary: ${sanitizeForTerminal(it)}") }
    for (candidate in report.candidates) {
        val verdict = if (candidate.affected) "affected" else "not affected"
        val fixed = if (candidate.fixedVersions.isEmpty()) "" else " (fixed in ${candidate.fixedVersions.joinToString(" / ")})"
        val via = if (candidate.source == VulnerabilitySources.OSV) "" else " [${candidate.source}]"
        println(sanitizeForTerminal("  ${candidate.pkg.name} ${candidate.version}: $verdict$fixed$via"))
    }
    for (skipped in report.unchecked) println(sanitizeForTerminal("  ${skipped.pkg.name}: not checked, ${skipped.reason}"))
    for (note in report.notes) println("note: ${sanitizeForTerminal(note)}")
}

/**
 * The `--json` output of a full scan: the report, and with `--fail-on` the verdict as
 * `failOn: {threshold, failing, passed}` (the exit code is 1 when it did not pass).
 */
internal fun scanJson(result: ScanResult.Full, threshold: Severity?, failing: Int): JsonObject {
    val report = CliJson.parseToJsonElement(result.report.toJson()).jsonObject
    if (threshold == null) return report
    return buildJsonObject {
        for ((key, value) in report) put(key, value)
        put(
            "failOn",
            buildJsonObject {
                put("threshold", JsonPrimitive(threshold.label))
                put("failing", JsonPrimitive(failing))
                put("passed", JsonPrimitive(failing == 0))
            },
        )
    }
}

/**
 * The `--json` output of `scan --cve`, also the result of the MCP `scan` tool with `cve`: the verdict, the vulnerability
 * and one entry per package of the image it names, with that package's verdict and fixed versions.
 */
internal fun cveJson(result: ScanResult.Cve): JsonObject {
    val report = result.report
    return buildJsonObject {
        put("image", result.image)
        put("platform", result.platform)
        put("id", report.id)
        put("affected", report.candidates.any { it.affected })
        put("notPresent", report.notPresent)
        put("message", report.message)
        report.summary?.let { put("summary", it) }
        if (report.aliases.isNotEmpty()) putJsonArray("aliases") { report.aliases.forEach { add(it) } }
        putJsonArray("packages") {
            for (candidate in report.candidates) {
                addJsonObject {
                    put("name", candidate.pkg.namespace?.let { "$it:${candidate.pkg.name}" } ?: candidate.pkg.name)
                    put("version", candidate.version)
                    put("ecosystem", candidate.queried.ecosystem)
                    put("source", candidate.source)
                    put("affected", candidate.affected)
                    if (candidate.fixedVersions.isNotEmpty()) putJsonArray("fixedVersions") { candidate.fixedVersions.forEach { add(it) } }
                    candidate.pkg.location?.let { put("location", it) }
                    candidate.pkg.purl?.let { put("purl", it) }
                }
            }
        }
        if (report.unchecked.isNotEmpty()) {
            putJsonArray("unchecked") {
                for (skipped in report.unchecked) {
                    addJsonObject {
                        put("name", skipped.pkg.name)
                        put("reason", skipped.reason)
                    }
                }
            }
        }
        put("source", CompactJson.encodeToJsonElement(ScanSource.serializer(), result.source))
        if (report.notes.isNotEmpty()) putJsonArray("notes") { report.notes.forEach { add(it) } }
    }
}

private const val SUMMARY_WIDTH = 60

/** Prints [rows] under [header] in columns two spaces apart, untrusted cells sanitized. */
internal fun printTable(header: List<String>, rows: List<List<String>>) {
    val cells = (listOf(header) + rows).map { row -> row.map { sanitizeForTerminal(it) } }
    val widths = header.indices.map { i -> cells.maxOf { it[i].length } }
    for (row in cells) {
        println(row.mapIndexed { i, cell -> if (i == row.lastIndex) cell else cell.padEnd(widths[i]) }.joinToString("  ").trimEnd())
    }
}
