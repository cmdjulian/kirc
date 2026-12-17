package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.ScanResult
import de.cmdjulian.kirc.cli.service.hiddenUnknownNote
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.supplychain.osv.ScanReport
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilitySources

/** The vulnerabilities of a full scan [result]: the counts per severity, then one table row per affected package. */
internal fun renderScan(result: ScanResult.Full, view: ReportView = ReportView()): String {
    val report = result.report
    view.section("Vulnerability scan")
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(result.image))} ${gray("(${clean(result.platform)})")}",
            "SBOM" to sourceText(report.source),
            "OS" to report.os?.let { clean(it.prettyName ?: listOfNotNull(it.id, it.versionId).joinToString(" ")) }.orEmpty(),
            "Sources" to report.sources.joinToString(" ${gray("·")} ") { sourceLabel(it) },
            "Scanned" to scannedText(report),
            "Found" to foundText(report),
        ),
    )
    if (report.findings.isNotEmpty()) {
        view.section("Vulnerabilities (${report.counts.total})")
        findingsTable(report, view)
        val fixable = report.findings.count { finding -> finding.packages.any { it.fixedVersions.isNotEmpty() } }
        if (fixable in 1 until report.findings.size) {
            view.line()
            view.line(gray("$fixable of ${report.findings.size} have a fixed version: --fixable lists those, --json has all details"))
        }
    }
    if (report.unscanned.isNotEmpty()) {
        view.section("Not scanned (${report.unscannedPackages})")
        for (group in report.unscanned) {
            val examples = if (group.examples.isEmpty()) "" else gray(" (${group.examples.joinToString(", ") { clean(it) }})")
            view.line("${yellow("•")} ${group.count} package${if (group.count == 1) "" else "s"}: ${clean(group.reason)}$examples")
        }
    }
    notes(report.notes, view)
    return view.text()
}

/** The verdict of `scan --cve` for [result]: affected or not, by which packages, fixed in which versions. */
internal fun renderCve(result: ScanResult.Cve, view: ReportView = ReportView()): String {
    val report = result.report
    val affected = report.candidates.filter { it.affected }
    view.section(clean(report.id))
    val verdict = when {
        affected.isNotEmpty() -> "${bold(red("✘ Affected"))}  ${gray(
            "${affected.size} package${if (affected.size == 1) "" else "s"} affected",
        )}"

        report.notPresent -> "${bold(green("✔ Not affected"))}  ${gray("no affected package is in the image")}"

        else -> "${bold(green("✔ Not affected"))}  ${gray("the installed versions are not affected")}"
    }
    view.line(verdict)
    view.line()
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(result.image))} ${gray("(${clean(result.platform)})")}",
            "SBOM" to sourceText(result.source),
            "Summary" to report.summary?.let(::clean).orEmpty(),
            "Aliases" to report.aliases.joinToString(", ") { clean(it) },
            "Advisory" to advisoryUrls(report.id, report.aliases).joinToString("\n") { link(it, it) },
            "Details" to clean(report.message.removePrefix("${report.id}: ")),
        ),
    )
    if (report.candidates.isNotEmpty()) {
        view.section("Packages checked (${report.candidates.size})")
        view.table(
            listOf(
                TableColumn("", whole = true),
                TableColumn("Package"),
                TableColumn("Installed", whole = true),
                TableColumn("Fixed in", style = { if (it == "-") gray(it) else green(it) }),
                TableColumn("Location", secondary = true, style = { gray(it) }),
            ),
            report.candidates.map { candidate ->
                listOf(
                    (if (candidate.affected) "✘ affected" else "✔ not affected") +
                        if (candidate.source == VulnerabilitySources.OSV) "" else " (${sourceLabel(candidate.source)})",
                    clean(candidate.pkg.name),
                    clean(candidate.version),
                    clean(candidate.fixedVersions.joinToString(" / ").ifEmpty { "-" }),
                    clean(candidate.pkg.location.orEmpty()),
                )
            },
        ) { row, column, text -> if (column == 0) (if (report.candidates[row].affected) red(text) else green(text)) else text }
    }
    if (report.unchecked.isNotEmpty()) {
        view.section("Not checked (${report.unchecked.size})")
        for (skipped in report.unchecked) view.line("${yellow("•")} ${clean(skipped.pkg.name)}: ${clean(skipped.reason)}")
    }
    notes(report.notes, view)
    return view.text()
}

/**
 * One row per affected package (severity, id, score and summary only on a finding's first row); the summary is the last
 * column, cut with `…` after [SUMMARY_LINES] lines and without a leading package name the Package column shows. The
 * summary gets up to [SUMMARY_TARGET] columns before the package name and fixed versions get more than a share (they
 * wrap at `/`); a terminal too narrow for a readable summary leaves the column out (`--plain` and `--json` have it).
 */
private fun findingsTable(report: ScanReport, view: ReportView) {
    val findings = report.findings.flatMap { finding ->
        finding.packages.mapIndexed { i, pkg -> Triple(finding, i == 0, pkg) }
    }
    val cells = findings.map { (finding, first, pkg) ->
        listOf(
            if (first) finding.severity.label.uppercase() else "",
            if (first) clean(finding.id) + if (finding.source == VulnerabilitySources.NVD) " nvd" else "" else "",
            if (first) finding.score?.toString().orEmpty() else "",
            clean(pkg.name),
            clean(pkg.version),
            clean(pkg.fixedVersions.joinToString(" / ").ifEmpty { "-" }),
            if (first) summaryText(finding.summary, pkg.name) else "",
        )
    }
    val fixedStyle: (String) -> String = { if (it == "-") gray(it) else green(it) }
    val columns = listOf(
        TableColumn("Severity", whole = true),
        TableColumn("ID", whole = true),
        TableColumn("Score", whole = true),
        TableColumn("Package"),
        TableColumn("Installed", whole = true),
        TableColumn("Fixed in", maxLines = SUMMARY_LINES, style = fixedStyle),
        TableColumn("Summary", secondary = true, maxLines = SUMMARY_LINES),
    )
    val natural = naturalWidths(columns, cells)
    val shared = view.width - TABLE_CELL_PADDING * columns.size - columns.indices.filter { columns[it].whole }.sumOf { natural[it] }
    // the package and the fixed versions first get a part of their width, the summary up to its target, then the rest
    var pkg = minOf(natural[PACKAGE_COLUMN], PACKAGE_SHARE)
    var fixed = minOf(natural[FIXED_COLUMN], FIXED_SHARE)
    var extra = shared - pkg - fixed - minOf(natural[SUMMARY_COLUMN], SUMMARY_TARGET)
    if (extra > 0) {
        val more = minOf(extra, natural[PACKAGE_COLUMN] - pkg)
        pkg += more
        extra -= more
        fixed += minOf(extra, natural[FIXED_COLUMN] - fixed)
    }
    val summaries = cells.any { it[SUMMARY_COLUMN].isNotEmpty() }
    val withSummary = summaries && shared - pkg - fixed >= minOf(MIN_SUMMARY_WIDTH, natural[SUMMARY_COLUMN])
    val fitted = columns.mapIndexed { i, column ->
        when (i) {
            PACKAGE_COLUMN -> TableColumn(column.header, maxWidth = pkg)
            FIXED_COLUMN -> TableColumn(column.header, maxLines = SUMMARY_LINES, maxWidth = fixed, style = fixedStyle)
            else -> column
        }
    }
    view.table(
        if (withSummary) fitted else fitted.take(SUMMARY_COLUMN),
        if (withSummary) cells else cells.map { it.take(SUMMARY_COLUMN) },
    ) { row, column, text ->
        val finding = findings[row].first
        when {
            column == 0 -> severityStyle(finding.severity)(text)

            column == 1 && text.isNotEmpty() && finding.source == VulnerabilitySources.NVD ->
                "${link(bold(clean(finding.id)), nvdUrl(finding.id))} ${gray("nvd")}"

            column == 1 && text.isNotEmpty() -> link(bold(text), osvUrl(finding.id))

            else -> text
        }
    }
    if (summaries && !withSummary) view.line(gray("summaries left out at this width: widen the terminal, or --plain/--json"))
}

/**
 * The [summary] of a finding for its table row: without a leading [pkg] name (`golang.org/x/crypto: Invoking ...`),
 * which the Package column next to it shows; empty without one.
 */
internal fun summaryText(summary: String?, pkg: String): String {
    val text = summary?.takeIf { it.isNotBlank() }?.let(::clean)?.trim() ?: return ""
    if (!text.startsWith(pkg) || text.length == pkg.length) return text
    val rest = text.substring(pkg.length)
    if (!rest.startsWith(":") && !rest.startsWith(" ")) return text
    val stripped = rest.removePrefix(":").trim()
    return if (stripped.isEmpty()) text else stripped.replaceFirstChar { it.uppercaseChar() }
}

/** The column of a finding's package name. */
private const val PACKAGE_COLUMN = 3

/** The column of a finding's fixed versions. */
private const val FIXED_COLUMN = 5

/** The width a package name gets before the summary has its [SUMMARY_TARGET]. */
private const val PACKAGE_SHARE = 24

/** The width the fixed versions get before the summary has its [SUMMARY_TARGET]. */
private const val FIXED_SHARE = 12

/** The width the summary gets before the package name and the fixed versions get more than their share. */
private const val SUMMARY_TARGET = 60

/** The column of a finding's summary, the last one. */
private const val SUMMARY_COLUMN = 6

/** The most lines a summary takes before it is cut with `…`. */
private const val SUMMARY_LINES = 2

/** The narrowest summary column worth showing. */
private const val MIN_SUMMARY_WIDTH = 20

/** The left and right padding of a table cell. */
private const val TABLE_CELL_PADDING = 2

/** The NVD page of a CVE id. */
internal fun nvdUrl(id: String): String = "https://nvd.nist.gov/vuln/detail/${encodeId(id)}"

/** The display name of a vulnerability database, see [VulnerabilitySources]. */
private fun sourceLabel(source: String): String = when (source) {
    VulnerabilitySources.OSV -> "OSV"
    VulnerabilitySources.NVD -> "NVD"
    else -> clean(source)
}

/** The OSV page of a vulnerability id; OSV knows CVE, GHSA and the distribution and ecosystem ids. */
internal fun osvUrl(id: String): String = "https://osv.dev/vulnerability/${encodeId(id)}"

/**
 * The advisories of [id] and its [aliases]: OSV's page, then GitHub's for a GHSA id and NVD's for a CVE id, each once.
 */
internal fun advisoryUrls(id: String, aliases: List<String>): List<String> {
    val ids = listOf(id) + aliases
    return buildList {
        add(osvUrl(id))
        ids.firstOrNull { it.startsWith("GHSA-") }?.let { add("https://github.com/advisories/${encodeId(it)}") }
        ids.firstOrNull { it.startsWith("CVE-") }?.let { add(nvdUrl(it)) }
    }.distinct()
}

/** [id] for a URL path: OSV ids are letters, digits, `-`, `.`, `_` and `:`; anything else is dropped. */
private fun encodeId(id: String): String = id.filter { it.isLetterOrDigit() || it in "-._:" }

/** [text] as a link to [url] in terminals that support OSC 8 hyperlinks, plain text in the others. */
private fun link(text: String, url: String): String = TextStyles.hyperlink(url)(text)

private fun scannedText(report: ScanReport): String {
    val unscanned = if (report.unscannedPackages > 0) " ${gray("·")} ${yellow("${report.unscannedPackages} not scannable")}" else ""
    return "${report.scannedPackages} packages$unscanned"
}

/** `23 vulnerabilities  9 critical · 14 high`, each count in its severity's color; a green check when none. */
private fun foundText(report: ScanReport): String {
    val c = report.counts
    val hidden = report.hiddenUnknownNote().let { if (it.isEmpty()) "" else " ${gray("·")} ${yellow(it)}" }
    if (c.total == 0 && hidden.isNotEmpty()) return "${yellow("no vulnerabilities match the filters")}$hidden"
    if (c.total == 0) return bold(green("✔ no known vulnerabilities"))
    val parts =
        listOf(
            Severity.CRITICAL to c.critical,
            Severity.HIGH to c.high,
            Severity.MEDIUM to c.medium,
            Severity.LOW to c.low,
            Severity.UNKNOWN to c.unknown,
        )
            .filter { it.second > 0 }
            .joinToString(" ${gray("·")} ") { (severity, count) -> severityStyle(severity)("$count ${severity.label}") }
    return "${bold(plural(c.total, "vulnerability", "vulnerabilities"))}: $parts$hidden"
}

private fun severityStyle(severity: Severity): (String) -> String = when (severity) {
    Severity.CRITICAL -> { text -> bold(red(text)) }
    Severity.HIGH -> { text -> red(text) }
    Severity.MEDIUM -> { text -> yellow(text) }
    Severity.LOW -> { text -> blue(text) }
    Severity.UNKNOWN -> { text -> gray(text) }
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
