package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.OverflowWrap
import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.Whitespace
import com.github.ajalt.mordant.rendering.Widget
import com.github.ajalt.mordant.table.ColumnWidth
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
        view.widget(findingsTable(report, view.width))
        val fixable = report.findings.count { finding -> finding.packages.any { it.fixedVersions.isNotEmpty() } }
        if (fixable in 1 until report.findings.size) {
            view.line()
            view.line(gray("$fixable of ${report.findings.size} have a fixed version; --fixable lists only those, --json has all details"))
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
 * One row per affected package (severity, id and score only on a finding's first row), the finding's summary on a gray
 * line of its own under its rows, so a long summary does not squeeze the columns.
 */
private fun findingsTable(report: ScanReport, width: Int): Widget {
    val headers = listOf("Severity", "ID", "Score", "Package", "Installed", "Fixed in")
    val whole = setOf(0, 1, 2, 4)
    val rows = report.findings.map { finding ->
        finding to finding.packages.mapIndexed { i, pkg ->
            listOf(
                if (i == 0) finding.severity.label.uppercase() else "",
                if (i == 0) clean(finding.id) + if (finding.source == VulnerabilitySources.NVD) " nvd" else "" else "",
                if (i == 0) finding.score?.toString().orEmpty() else "",
                clean(pkg.name),
                clean(pkg.version),
                clean(pkg.fixedVersions.joinToString(" / ").ifEmpty { "-" }),
            )
        }
    }
    val all = rows.flatMap { it.second }
    val natural = headers.indices.map { i -> maxOf(headers[i].length, all.maxOfOrNull { it[i].length } ?: 0) }
    val available = width - TABLE_CELL_PADDING * headers.size
    val widths = fillWidth(fitColumnWidths(natural, whole, emptySet(), available), available)
    return sectionTable {
        headers.indices.forEach { i ->
            column(i) {
                this.width = ColumnWidth(priority = headers.size - i, width = widths[i])
                if (i in whole) {
                    whitespace = Whitespace.NOWRAP
                } else {
                    whitespace = Whitespace.NORMAL
                    overflowWrap = OverflowWrap.BREAK_WORD
                }
            }
        }
        header { rowFrom(headers.map { bold(it) }) }
        body {
            for ((finding, packageRows) in rows) {
                val style = severityStyle(finding.severity)
                for (cells in packageRows) {
                    row {
                        cell(style(cells[0]))
                        cell(
                            when {
                                cells[1].isEmpty() -> ""

                                finding.source == VulnerabilitySources.NVD -> "${link(bold(clean(finding.id)), nvdUrl(finding.id))} ${gray(
                                    "nvd",
                                )}"

                                else -> link(bold(cells[1]), osvUrl(finding.id))
                            },
                        )
                        cell(cells[2])
                        cell(cells[3])
                        cell(cells[4])
                        cell(if (cells[5] == "-") gray(cells[5]) else green(cells[5]))
                    }
                }
                val summary = finding.summary?.takeIf { it.isNotBlank() } ?: continue
                row {
                    cell("")
                    cell(gray(clean(summary))) {
                        columnSpan = headers.size - 1
                        whitespace = Whitespace.NORMAL
                        overflowWrap = OverflowWrap.BREAK_WORD
                    }
                }
            }
        }
    }
}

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
