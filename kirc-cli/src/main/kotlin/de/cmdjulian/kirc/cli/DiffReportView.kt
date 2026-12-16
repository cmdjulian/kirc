package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import java.util.Locale
import kotlin.math.abs

/** The rows per section `diff` lists by default. */
internal const val DEFAULT_DIFF_ROWS: Int = 30

private const val SHORT_DIGEST = 12
private const val SHORT_SHA = 16
private const val PERCENT = 100.0
private const val ARROW = "→"
private const val MORE_HINT = "(--limit 0 for all, --json for tooling)"
private const val TAB_WIDTH = 8

/** Longer field names, package names and values do not widen their column. */
private const val FIELD_CAP = 28
private const val NAME_CAP = 40
private const val VALUE_CAP = 36

/**
 * The report of `kirc diff`: the two images (`A` and `B`), then one section per compared type in the arrow style
 * `field  A → B`, with `+` (only in B, green), `−` (only in A, red) and `~`/`↑`/`↓` (changed, yellow) markers. At
 * most [limit] rows per section (0: all), the rest counted. The file changes are drawn as a tree ([tree]). Each
 * `file=PATH` gets a section with its unified diff. Strings an image supplied are sanitized.
 */
internal fun renderDiff(
    report: DiffReport,
    view: ReportView = ReportView(),
    limit: Int = DEFAULT_DIFF_ROWS,
    tree: FileTreeOptions = FileTreeOptions(),
): String {
    images(report, view)
    if (report.identical) {
        view.line()
        view.line(bold(green("✔ The images are identical (same manifest digest)")))
        return view.text()
    }
    val rows = RowLimit(limit)
    report.size?.let { sizeSection(it, view) }
    report.metadata?.let { metadataSection(it, view, rows) }
    report.history?.let { historySection(it, view, rows) }
    report.layers?.let { layersSection(it, view, rows) }
    report.packages?.let { packagesSection(it, view, rows) }
    report.files?.let { filesSection(it, view, rows, tree) }
    report.fileDiffs?.forEach { renderFileDiff(report, it, view) }
    return view.text()
}

/** At most [limit] rows of a list (0: all). */
private class RowLimit(private val limit: Int) {
    fun <T> take(items: List<T>): List<T> = if (limit <= 0) items else items.take(limit)
}

/**
 * A cell of an aligned row: its plain [text], how it is styled, whether it aligns right, and the [gap] after it. A text
 * longer than [cap] does not widen its column (the rest of its row shifts instead).
 */
private class Cell(
    val text: String,
    val style: (String) -> String = { it },
    val right: Boolean = false,
    val gap: String = "  ",
    val cap: Int = Int.MAX_VALUE,
)

/** A change marker (`+`, `−`, `~`, ...) in [style], one space before the next cell. */
private fun marker(text: String, style: (String) -> String) = Cell(text, style, gap = " ")

/**
 * Lines whose cells are padded to the widest cell of their column (the last cell is not padded); one-cell rows span
 * all columns, empty rows are left out.
 */
private fun ReportView.rows(rows: List<List<Cell>>) {
    val aligned = rows.filter { it.size > 1 }
    val widths = IntArray(aligned.maxOfOrNull { it.size } ?: 0) { column ->
        aligned.filter { column < it.lastIndex && it[column].text.length <= it[column].cap }.maxOfOrNull { it[column].text.length } ?: 0
    }
    for (row in rows.filter { it.isNotEmpty() }) {
        val text = StringBuilder()
        row.forEachIndexed { column, cell ->
            val padded = when {
                column == row.lastIndex -> cell.text
                cell.right -> cell.text.padStart(widths[column])
                else -> cell.text.padEnd(widths[column])
            }
            text.append(cell.style(padded))
            if (column < row.lastIndex) text.append(cell.gap)
        }
        line(text.toString())
    }
}

/** `… 8 more removed (--limit 0 for all, --json for tooling)`, when [shown] of [total] were listed. */
private fun moreRow(total: Int, shown: Int, what: String = ""): List<Cell> = if (total >
    shown
) {
    listOf(Cell("… ${total - shown} more${if (what.isEmpty()) "" else " $what"}  $MORE_HINT", { gray(it) }))
} else {
    emptyList()
}

private fun images(report: DiffReport, view: ReportView) {
    view.rows(
        listOf("A" to report.imageA, "B" to report.imageB).map { (label, info) ->
            val layers = "${info.layers} ${if (info.layers == 1) "layer" else "layers"}"
            listOf(
                Cell(label, { bold(if (label == "A") red(it) else green(it)) }),
                Cell(clean(info.name), { bold(it) }),
                Cell("${clean(info.platform)} · $layers · ${ProgressRenderer.formatBytes(info.compressedSizeBytes)}"),
                Cell(info.digest.removePrefix("sha256:").take(SHORT_DIGEST), { gray(it) }),
            )
        },
    )
}

private fun sizeSection(size: SizeDiff, view: ReportView) {
    view.section("Size")
    val rows = mutableListOf(sizeRow("compressed", size.compressedA, size.compressedB, ""))
    val uncompressedA = size.uncompressedA
    val uncompressedB = size.uncompressedB
    val prefix = if (size.uncompressedExact) "" else "~"
    val complete = size.unknownLayersA == 0 && size.unknownLayersB == 0
    if (uncompressedA != null && uncompressedB != null && complete) {
        rows += sizeRow("uncompressed", uncompressedA, uncompressedB, prefix)
    } else {
        // a partial sum: no delta, which would compare different layers
        rows += listOf(
            Cell("uncompressed"),
            Cell(uncompressedA?.let { prefix + ProgressRenderer.formatBytes(it) } ?: "unknown", right = true),
            Cell(ARROW, { gray(it) }),
            Cell(uncompressedB?.let { prefix + ProgressRenderer.formatBytes(it) } ?: "unknown", right = true),
            Cell(unknownLayersNote(size), { gray(it) }),
        )
    }
    view.rows(rows)
}

/** `(1 layer of A, 2 layers of B unknown: range request failed)`: the layers the uncompressed sizes leave out. */
private fun unknownLayersNote(size: SizeDiff): String {
    fun layers(count: Int, image: String) = count.takeIf { it > 0 }?.let { "$it ${if (it == 1) "layer" else "layers"} of $image" }
    val parts = listOfNotNull(layers(size.unknownLayersA, "A"), layers(size.unknownLayersB, "B"))
    val what = if (parts.isEmpty()) "a layer" else parts.joinToString(", ")
    return "($what unknown${size.unknownReason?.let { ": ${clean(it)}" }.orEmpty()})"
}

private fun sizeRow(label: String, a: Long, b: Long, prefix: String): List<Cell> {
    val delta = b - a
    val sign = if (delta < 0) "−" else "+"
    val percent = if (a > 0) "($sign%.1f%%)".format(Locale.ROOT, abs(delta) * PERCENT / a) else ""
    return listOf(
        Cell(label),
        Cell(prefix + ProgressRenderer.formatBytes(a), right = true),
        Cell(ARROW, { gray(it) }),
        Cell(prefix + ProgressRenderer.formatBytes(b), right = true),
        Cell(signedBytes(delta), deltaStyle(delta), right = true),
        Cell(percent, deltaStyle(delta)),
    )
}

private fun metadataSection(changes: List<MetadataChange>, view: ReportView, limit: RowLimit) {
    view.section("Metadata  ${changes.size} changed")
    if (changes.isEmpty()) return view.line(gray("no differences"))
    val shown = limit.take(changes)
    val fieldWidth = shown.maxOf { clean(it.field).length }
    val rows = ArrayList<List<Cell>>()
    for (change in shown) {
        val (sign, style) = when {
            change.a == null -> "+" to green
            change.b == null -> "−" to red
            else -> "~" to yellow
        }
        val field = clean(change.field)
        val a = change.a?.let(::clean).orEmpty()
        val b = change.b?.let(::clean).orEmpty()
        val arrow = if (change.a != null && change.b != null) ARROW else ""
        // marker, field, A, arrow, B and their gaps
        if (2 + fieldWidth + 2 + a.length + 2 + arrow.length + 2 + b.length <= view.width) {
            rows += listOf(
                marker(sign) { style(it) },
                Cell(field, { bold(it) }, cap = FIELD_CAP),
                Cell(a, cap = VALUE_CAP),
                Cell(arrow, { gray(it) }),
                Cell(b),
            )
        } else {
            // too long for one line: the values below the field
            rows += listOf(marker(sign) { style(it) }, Cell(field, { bold(it) }))
            if (change.a != null) rows += listOf(Cell("  ${if (change.b != null) "A" else " "} $a", { red(it) }))
            if (change.b != null) rows += listOf(Cell("  ${if (change.a != null) "B" else " "} $b", { green(it) }))
        }
    }
    rows += moreRow(changes.size, shown.size)
    view.rows(rows)
}

private fun historySection(history: HistoryDiff, view: ReportView, limit: RowLimit) {
    view.section("History  −${history.removed} +${history.added}")
    val changed = history.steps.filter { it.change != FileChange.UNCHANGED }
    if (changed.isEmpty()) return view.line(gray("no differences (${history.stepsA} steps)"))
    val shown = limit.take(changed)
    val commandWidth = (view.width - 12).coerceAtLeast(MIN_COMMAND_WIDTH)
    view.rows(
        shown.map { step ->
            val index = if (step.change == FileChange.ADDED) step.indexB else step.indexA
            listOf(
                marker(changeMarker(step.change), changeStyle(step.change)),
                Cell("#$index", { gray(it) }, right = true),
                Cell(ellipsize(clean(step.command), commandWidth), changeStyle(step.change)),
            )
        } + listOf(moreRow(changed.size, shown.size)).filter { it.isNotEmpty() },
    )
}

private const val MIN_COMMAND_WIDTH = 20

private fun layersSection(layers: LayersDiff, view: ReportView, limit: RowLimit) {
    view.section("Layers  ${layers.shared} shared · −${layers.onlyA} +${layers.onlyB}")
    if (layers.rows.isEmpty()) return view.line(gray("no layers"))
    val shown = limit.take(layers.rows)
    fun side(digest: String?, size: Long?) =
        digest?.let { "${it.removePrefix("sha256:").take(SHORT_DIGEST)} ${ProgressRenderer.formatBytes(size ?: 0)}" }.orEmpty()
    val fixed = 2 + 4 + 2 * (SHORT_DIGEST + 12) + 8
    val commandWidth = (view.width - fixed).coerceAtLeast(MIN_COMMAND_WIDTH)
    view.rows(
        shown.map { row ->
            val style = when (row.change) {
                FileChange.UNCHANGED -> { text: String -> gray(text) }
                else -> changeStyle(row.change)
            }
            listOf(
                marker(if (row.change == FileChange.UNCHANGED) "=" else changeMarker(row.change), style),
                Cell("#${row.index}", { gray(it) }, right = true),
                Cell(side(row.digestA, row.sizeA)),
                Cell(if (row.change == FileChange.MODIFIED) ARROW else "", { gray(it) }),
                Cell(if (row.change == FileChange.UNCHANGED) "" else side(row.digestB, row.sizeB)),
                Cell(ellipsize(clean(row.commandB ?: row.commandA.orEmpty()), commandWidth), style),
            )
        } + listOf(moreRow(layers.rows.size, shown.size)).filter { it.isNotEmpty() },
    )
}

private fun packagesSection(packages: PackagesDiff, view: ReportView, limit: RowLimit) {
    view.section("Packages  ${packages.changed.size} changed · ${packages.added.size} added · ${packages.removed.size} removed")
    val rows = ArrayList<List<Cell>>()
    if (packages.osA != packages.osB) {
        val removedOs = packages.removed.count { isOsPackageType(it.type) }
        val note = if (packages.osB == null && removedOs > 0) "  ($removedOs ${osTypes(packages.removed)} packages removed)" else ""
        val os = "${packages.osA?.let(::clean) ?: "none"} $ARROW ${packages.osB?.let(::clean) ?: "none"}$note"
        rows += listOf(Cell("${bold("OS")}  $os"))
    }
    val changed = limit.take(packages.changed)
    for (change in changed) {
        val sign = when (change.direction) {
            VersionChange.UPGRADED -> "↑"
            VersionChange.DOWNGRADED -> "↓"
            VersionChange.CHANGED -> "~"
        }
        rows += listOf(
            marker(sign) { yellow(it) },
            Cell(clean(change.type), { gray(it) }),
            Cell(clean(change.name), cap = NAME_CAP),
            Cell(clean(change.a), right = true, cap = VALUE_CAP),
            Cell(ARROW, { gray(it) }),
            Cell(clean(change.b)),
        )
    }
    rows += moreRow(packages.changed.size, changed.size, "changed")
    for ((list, sign) in listOf(packages.added to "+", packages.removed to "−")) {
        val shown = limit.take(list)
        val style: (String) -> String = if (sign == "+") { text -> green(text) } else { text -> red(text) }
        for (pkg in shown) {
            rows +=
                listOf(
                    marker(sign, style),
                    Cell(clean(pkg.type), { gray(it) }),
                    Cell(clean(pkg.name), cap = NAME_CAP),
                    Cell(clean(pkg.version)),
                )
        }
        rows += moreRow(list.size, shown.size, if (sign == "+") "added" else "removed")
    }
    rows.removeAll { it.isEmpty() }
    when {
        rows.isNotEmpty() -> view.rows(rows)
        packages.packagesA + packages.packagesB == 0 -> view.line(gray("no packages detected"))
        else -> view.line(gray("no differences (${packages.packagesB} packages)"))
    }
    for (note in packages.notes) view.line(gray("! ${clean(note)}"))
}

private fun osTypes(removed: List<PackageVersion>): String =
    removed.map { it.type }.filter(::isOsPackageType).distinct().sorted().joinToString("/")

/**
 * The file changes as a tree: marker, `├── `/`└── ` connectors and name, size (`old → new` and the delta of a modified
 * path; a directory's totals), owner, then what else changed.
 */
private fun filesSection(files: FilesDiff, view: ReportView, limit: RowLimit, tree: FileTreeOptions) {
    view.section("Files  +${files.added} −${files.removed} ~${files.modified} · ${sizeChange(files.sizeA, files.sizeB)}")
    val drawn = fileTreeRows(tree.entries ?: files.entries, tree.sort, tree.depth)
    if (drawn.isEmpty()) {
        view.line(gray("no differences"))
    } else {
        val shown = limit.take(drawn)
        val owners = shown.any { !it.entry.owner.isNullOrEmpty() || "owner" in it.entry.changed }
        view.rows(shown.map { treeRow(it, owners) } + listOf(moreRow(drawn.size, shown.size)).filter { it.isNotEmpty() })
    }
    if (files.mtimeOnly >
        0
    ) {
        view.line(
            gray("${files.mtimeOnly} ${if (files.mtimeOnly == 1) "file differs" else "files differ"} in the modification time only"),
        )
    }
}

/** A line of the tree; the owner column only when [owners] (an older report has none). */
private fun treeRow(row: FileTreeRow, owners: Boolean): List<Cell> {
    val entry = row.entry
    val style = changeStyle(entry.change)
    val prefix = row.prefix
    val name = prefix + clean(row.name)
    val owner = when {
        "owner" in entry.changed -> "${entry.ownerA} $ARROW ${entry.ownerB}"
        else -> entry.owner.orEmpty()
    }
    return listOfNotNull(
        marker(changeMarker(entry.change), style),
        Cell(name, { gray(it.take(prefix.length)) + style(it.drop(prefix.length)) }, cap = NAME_CAP + NAME_CAP / 2),
        Cell(treeSize(entry), right = true),
        Cell(
            if (entry.change == FileChange.MODIFIED && entry.delta != 0L) signedBytes(entry.delta) else "",
            deltaStyle(entry.delta),
            right = true,
        ),
        Cell(owner, { gray(it) }).takeIf { owners },
        Cell(treeDetail(entry, row.hidden), { gray(it) }),
    )
}

/** The size of a tree line: an added or removed path's, `old → new` for a modified directory or a file of another size. */
private fun treeSize(entry: FileDiffEntry): String = when {
    entry.type != "file" && entry.type != "dir" -> ""

    entry.change == FileChange.ADDED -> ProgressRenderer.formatBytes(entry.sizeB ?: 0)

    entry.change == FileChange.REMOVED -> ProgressRenderer.formatBytes(entry.sizeA ?: 0)

    entry.type == "dir" || "size" in entry.changed ->
        "${ProgressRenderer.formatBytes(entry.sizeA ?: 0)} $ARROW ${ProgressRenderer.formatBytes(entry.sizeB ?: 0)}"

    entry.type == "file" -> ProgressRenderer.formatBytes(entry.sizeB ?: entry.sizeA ?: 0)

    else -> ""
}

/** What else changed in a tree line (mode, link, type, content) and the changed paths below it that are not drawn. */
private fun treeDetail(entry: FileDiffEntry, hidden: Int): String = buildList {
    val target = when (entry.change) {
        FileChange.ADDED -> entry.linkB
        FileChange.REMOVED -> entry.linkA
        else -> null
    }
    target?.let { add("$ARROW ${clean(it)}") }
    entry.changed.filter { it != "size" && it != "owner" && it != CHILDREN_CHANGED }.forEach { attribute ->
        add(
            when (attribute) {
                "mode" -> "mode ${entry.modeA} $ARROW ${entry.modeB}"
                "link" -> "link ${entry.linkA?.let(::clean) ?: NONE} $ARROW ${entry.linkB?.let(::clean) ?: NONE}"
                else -> attribute
            },
        )
    }
    if (hidden > 0) {
        add(
            when (entry.change) {
                FileChange.MODIFIED -> "$hidden ${if (hidden == 1) "change" else "changes"} below"
                else -> "$hidden ${if (hidden == 1) "entry" else "entries"}"
            },
        )
    }
}.joinToString(" · ")

/** `file=PATH`: a unified diff with `---`/`+++` lines naming image, size and layer, or size and SHA-256 of a binary file. */
private fun renderFileDiff(report: DiffReport, file: FileDiff, view: ReportView) {
    view.section("File ${clean(file.path)}")
    view.line(bold(red(fileHeader("---", "A", report.imageA, file.a, file.missingA))), indent = false)
    view.line(bold(green(fileHeader("+++", "B", report.imageB, file.b, file.missingB))), indent = false)
    val diff = file.diff
    when {
        file.change == FileChange.UNCHANGED -> view.line(
            gray("identical content (sha256 ${file.a?.sha256?.take(SHORT_SHA)}…)"),
            indent = false,
        )

        diff != null -> for (line in diff) {
            val text = clean(expandTabs(line), keepSpaces = true)
            view.line(
                when {
                    line.startsWith("@@") -> cyan(text)
                    line.startsWith("+") -> green(text)
                    line.startsWith("-") -> red(text)
                    line.startsWith("\\") -> gray(text)
                    else -> text
                },
                indent = false,
            )
        }

        else -> {
            view.line(
                gray(if (file.tooLarge) "larger than 1 MiB, compared by size and SHA-256" else "binary file, compared by size and SHA-256"),
                indent = false,
            )
            view.rows(
                listOf(
                    listOf(
                        Cell("size"),
                        Cell(file.a?.let { ProgressRenderer.formatBytes(it.size) } ?: NONE),
                        Cell(ARROW, { gray(it) }),
                        Cell(file.b?.let { ProgressRenderer.formatBytes(it.size) } ?: NONE),
                    ),
                    listOf(
                        Cell("sha256"),
                        Cell(file.a?.sha256?.take(SHORT_SHA) ?: NONE),
                        Cell(ARROW, { gray(it) }),
                        Cell(file.b?.sha256?.take(SHORT_SHA) ?: NONE),
                    ),
                ),
            )
        }
    }
}

private fun fileHeader(prefix: String, label: String, image: DiffImageInfo, version: FileVersion?, missing: String?): String {
    val detail = if (version == null) {
        "(missing: ${clean(missing ?: "no such file")})"
    } else {
        listOfNotNull(
            ProgressRenderer.formatBytes(version.size),
            "layer ${version.layer}",
            version.resolvedPath?.let { "via ${clean(it)}" },
        ).joinToString(" · ")
    }
    return "$prefix $label  ${clean(image.name)}   $detail"
}

private fun expandTabs(line: String): String {
    if ('\t' !in line) return line
    val out = StringBuilder()
    for (c in line) {
        if (c == '\t') {
            // the first character is the diff marker, tab stops count from the content
            do out.append(' ') while ((out.length - 1) % TAB_WIDTH != 0)
        } else {
            out.append(c)
        }
    }
    return out.toString()
}

/** `15.4 MiB → 17.1 MiB (+1.6 MiB)`. */
internal fun sizeChange(a: Long, b: Long): String =
    "${ProgressRenderer.formatBytes(a)} $ARROW ${ProgressRenderer.formatBytes(b)} (${signedBytes(b - a)})"

/** [delta] as a readable size with its sign; `±0 B` for none. */
internal fun signedBytes(delta: Long): String = when {
    delta > 0 -> "+${ProgressRenderer.formatBytes(delta)}"
    delta < 0 -> "−${ProgressRenderer.formatBytes(-delta)}"
    else -> "±0 B"
}

private fun deltaStyle(delta: Long): (String) -> String = when {
    delta > 0 -> { text -> red(text) }
    delta < 0 -> { text -> green(text) }
    else -> { text -> gray(text) }
}

private fun changeMarker(change: FileChange): String = when (change) {
    FileChange.ADDED -> "+"
    FileChange.REMOVED -> "−"
    FileChange.MODIFIED -> "~"
    FileChange.UNCHANGED -> " "
}

private fun changeStyle(change: FileChange): (String) -> String = when (change) {
    FileChange.ADDED -> { text -> green(text) }
    FileChange.REMOVED -> { text -> red(text) }
    FileChange.MODIFIED -> { text -> yellow(text) }
    FileChange.UNCHANGED -> { text -> gray(text) }
}

private fun ellipsize(text: String, max: Int): String = if (text.length <= max) text else text.take(max - 1) + "…"

private const val NONE = "(none)"

private fun clean(text: String, keepSpaces: Boolean = false): String = sanitizeForTerminal(text, whitespaceAsSpace = !keepSpaces)
