package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.SbomResult
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.PackageTypes
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomDocument
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage

/** A full sha256 digest, shortened to 12 hex digits for display. */
private val LONG_DIGEST = Regex("""sha256:([0-9a-f]{12})[0-9a-f]{52}""")

/**
 * The rich view of a `sbom` [result]: where the SBOM came from and the package counts per ecosystem, then the
 * packages in a table, sorted by ecosystem and name. With `--package` only the matching packages are listed.
 */
internal fun renderSbom(result: SbomResult, document: SbomDocument, view: ReportView = ReportView()): String =
    renderPackageReport("SBOM", sourceText(result.source), result, document, view)

/**
 * The rich view of `analyze` (type packages): the packages detected from the layers of the image of [result], like
 * [renderSbom] shows an attached SBOM.
 */
internal fun renderPackages(result: SbomResult, document: SbomDocument, view: ReportView = ReportView()): String =
    renderPackageReport("Packages", "${yellow("detected")} from ${plural(result.source.layers.size, "layer")}", result, document, view)

private fun renderPackageReport(title: String, source: String, result: SbomResult, document: SbomDocument, view: ReportView): String {
    view.section(title)
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(result.image))} ${gray("(${clean(result.platform)})")}",
            "Source" to source,
            "OS" to result.document.os?.let(::osText).orEmpty(),
            "Packages" to packageCounts(result.document.packages),
        ),
    )
    val search = result.search
    val tableTitle = if (search != null) {
        "Packages named like '${clean(search.query)}' (${document.packages.size})"
    } else {
        "Packages (${document.packages.size})"
    }
    view.section(tableTitle)
    if (document.packages.isEmpty()) {
        view.line(yellow(if (search != null) "no package named like '${clean(search.query)}'" else "no packages found"))
    } else {
        val packages = if (search != null) document.packages else document.packages.sortedWith(PACKAGE_ORDER)
        // one location for all (a single Go binary, one package database) is shown once, not on every row
        val sharedLocation = packages.map { it.location }.distinct().singleOrNull()
        if (sharedLocation != null) view.line(gray("all found in ${clean(sharedLocation)}"))
        val columns = listOfNotNull(
            TableColumn("Type", whole = true, style = { gray(it) }),
            TableColumn("Name", style = { bold(it) }),
            TableColumn("Version", whole = true, style = { green(it) }),
            TableColumn("Location", secondary = true, style = { gray(it) }).takeIf {
                sharedLocation == null && packages.any { pkg -> pkg.location != null }
            },
        )
        view.table(
            columns,
            packages.map { pkg ->
                listOf(pkg.type, clean(displayName(pkg)), clean(pkg.version ?: "?"), clean(pkg.location.orEmpty())).take(columns.size)
            },
        )
    }
    notes(document.notes, view)
    return view.text()
}

private val PACKAGE_ORDER = compareBy<SbomPackage>({ it.type }, { it.namespace.orEmpty() }, { it.name }, { it.version.orEmpty() })

/** The package name with its namespace: `group:artifact` for Maven, `namespace/name` for the others. */
private fun qualifiedName(pkg: SbomPackage): String =
    pkg.namespace?.let { "$it${if (pkg.type == PackageTypes.MAVEN) ':' else '/'}${pkg.name}" } ?: pkg.name

/** The qualified name with who built it and its variant, if known: `openjdk (Eclipse Adoptium Temurin JRE)`. */
private fun displayName(pkg: SbomPackage): String {
    val details = listOfNotNull(pkg.supplier, pkg.variant).joinToString(" ")
    return if (details.isEmpty()) qualifiedName(pkg) else "${qualifiedName(pkg)} ($details)"
}

/** `51 · golang 38 · apk 12 · npm 1`: the total, then the count per ecosystem, most first. */
private fun packageCounts(packages: List<SbomPackage>): String {
    if (packages.isEmpty()) return "0"
    val perType =
        packages.groupingBy { it.type }.eachCount().entries.sortedWith(
            compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key },
        )
    return "${bold(packages.size.toString())}  ${gray("·")} " + perType.joinToString(" ${gray("·")} ") { "${cyan(it.key)} ${it.value}" }
}

private fun osText(os: OsRelease): String = clean(os.prettyName ?: listOfNotNull(os.id, os.versionId).joinToString(" "))

/**
 * Where an SBOM came from: attached (which attestation, which format; flagged when its signature does not verify) or
 * generated (from how many layers).
 */
internal fun sourceText(source: ScanSource): String {
    val description = clean(LONG_DIGEST.replace(source.description) { "sha256:${it.groupValues[1]}…" })
    return when {
        source.kind == "attached-sbom" && source.verification == UNVERIFIED ->
            "${red("attached, signature NOT verified")} ${gray("·")} $description"

        source.kind == "attached-sbom" -> "${green("attached")} ${gray("·")} $description"

        source.kind == "generated" -> "${yellow("generated")} from ${plural(source.layers.size, "layer")} ${gray("·")} $description"

        else -> description
    }
}

/** The [notes] of a report under their own heading, if any. */
internal fun notes(notes: List<String>, view: ReportView) {
    if (notes.isEmpty()) return
    view.section("Notes (${notes.size})")
    for (note in notes) view.line("${yellow("•")} ${clean(note)}")
}

/** [ScanSource.verification] of an attached SBOM whose signature does not verify. */
internal const val UNVERIFIED = "unverified"

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
