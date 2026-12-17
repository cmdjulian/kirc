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
    report.files?.let { filesSection(it, view, limit, tree) }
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
        rows.addAll(
            packageRows(
                marker(sign) { yellow(it) },
                clean(change.type),
                clean(change.name),
                listOf(Cell(clean(change.a), right = true, cap = VALUE_CAP), Cell(ARROW, { gray(it) }), Cell(clean(change.b))),
            ),
        )
    }
    rows += moreRow(packages.changed.size, changed.size, "changed")
    for ((list, sign) in listOf(packages.added to "+", packages.removed to "−")) {
        val shown = limit.take(list)
        val style: (String) -> String = if (sign == "+") { text -> green(text) } else { text -> red(text) }
        for (pkg in shown) {
            rows.addAll(packageRows(marker(sign, style), clean(pkg.type), clean(pkg.name), listOf(Cell(clean(pkg.version)))))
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

/**
 * The rows of a package: [marker], [type], [name] and its version cells [versions]. A name longer than the name column
 * wraps (at `/`, `-` and spaces) onto rows of its own above the one with the versions, so the version columns stay
 * aligned instead of moving right behind a long Go module path.
 */
private fun packageRows(marker: Cell, type: String, name: String, versions: List<Cell>): List<List<Cell>> {
    val lines = if (name.length <= NAME_CAP) listOf(name) else wrapCell(name, NAME_CAP)
    val continued = lines.dropLast(1).mapIndexed { i, line ->
        listOf(if (i == 0) marker else Cell(" ", gap = " "), Cell(if (i == 0) type else "", { gray(it) }), Cell(line))
    }
    val last = listOf(if (lines.size == 1) marker else Cell(" ", gap = " "), Cell(if (lines.size == 1) type else "", { gray(it) }))
    return continued + listOf(last + Cell(lines.last(), cap = NAME_CAP) + versions)
}

private fun osTypes(removed: List<PackageVersion>): String =
    removed.map { it.type }.filter(::isOsPackageType).distinct().sorted().joinToString("/")

/**
 * The file changes as a tree under a legend and column headers: marker, size (B's, A's for a removed path; a
 * directory's total), the delta of a modified path, then the tree (`├── `/`└── ` connectors, a directory bold and
 * ending with `/`) with what else changed behind the names. Each directory lists at most [limit] entries (0: all), then
 * a `… N more` line.
 */
private fun filesSection(files: FilesDiff, view: ReportView, limit: Int, tree: FileTreeOptions) {
    view.section("Files  +${files.added} −${files.removed} ~${files.modified} · ${sizeChange(files.sizeA, files.sizeB)}")
    val drawn = fileTreeRows(tree.entries ?: files.entries, tree.sort, tree.depth, limit)
    if (drawn.isEmpty()) {
        view.line(gray("no differences"))
    } else {
        fileTree(drawn, view)
    }
    if (files.mtimeOnly >
        0
    ) {
        view.line(
            gray("${files.mtimeOnly} ${if (files.mtimeOnly == 1) "file differs" else "files differ"} in the modification time only"),
        )
    }
}

/** The fewest columns the changes behind a name are cut to before they are left out. */
private const val MIN_TREE_CHANGES = 12

/** The room the changes column keeps: a longer path is followed by its changes instead of aligning them. */
private const val TREE_CHANGES_ROOM = 40

/**
 * The tree of [drawn] lines: the marker, Size and Δ columns right-aligned in front, so the tree keeps its full width,
 * then each path with its changes, aligned behind the longest path where the width allows and cut with `…` at its end.
 */
private fun fileTree(drawn: List<FileTreeRow>, view: ReportView) {
    val sizes = drawn.map { row -> row.entry?.let(::treeSize).orEmpty() }
    val deltas = drawn.map { row ->
        row.entry?.takeIf { it.change == FileChange.MODIFIED && it.delta != 0L }?.let { signedBytes(it.delta) }.orEmpty()
    }
    val paths = drawn.map { row -> row.prefix + clean(row.name) }
    val details = drawn.map { row ->
        val entry = row.entry
        when {
            entry != null -> treeDetail(entry, row.hidden)
            row.moreChanges > row.more -> "${row.moreChanges} changes"
            else -> ""
        }
    }
    val sizeWidth = maxOf("Size".length, sizes.maxOf { it.length })
    val deltaWidth = deltas.maxOf { it.length }.let { if (it == 0) 0 else maxOf("Δ".length, it) }
    // marker, size, delta and their gaps
    val lead = 2 + sizeWidth + 2 + if (deltaWidth > 0) deltaWidth + 2 else 0
    val pathWidth = paths.filterIndexed { i, _ -> details[i].isNotEmpty() }.maxOfOrNull { it.length } ?: 0
    // the changes column starts behind the longest path with changes, unless that leaves them too little room
    val changesRoom = minOf(details.maxOf { it.length }, TREE_CHANGES_ROOM)
    val withDetails = paths.indices.filter { details[it].isNotEmpty() }
    val changesAt = minOf(pathWidth + 2, view.width - lead - changesRoom).takeIf { at ->
        // a column only when most changes line up in it
        at >= "Path".length + 2 && withDetails.count { paths[it].length + 2 <= at } * 2 >= withDetails.size
    }

    val legend = "+ added  − removed  ~ modified"
    val sizeLegend = "   Size: in B (in A when removed), Δ = B − A"
    view.line(gray(if (legend.length + sizeLegend.length <= view.width) legend + sizeLegend else legend))
    val header = "  ${"Size".padStart(sizeWidth)}  " + (if (deltaWidth > 0) "${"Δ".padStart(deltaWidth)}  " else "") + "Path"
    view.line(bold(header) + if (changesAt != null) " ".repeat(changesAt - "Path".length) + bold("Changes") else "")
    view.line(gray("─".repeat(view.width)))
    val layout = TreeLayout(sizeWidth, deltaWidth, lead, changesAt, view.width)
    drawn.forEachIndexed { r, row -> view.line(treeLine(row, TreeCells(sizes[r], deltas[r], paths[r], details[r]), layout)) }
    if (drawn.any { it.entry == null }) {
        view.line(
            gray("… --limit N lists N entries per directory, --limit 0 all of them; --json for tooling"),
        )
    }
}

/** The column widths of a drawn tree: see [fileTree]. */
private class TreeLayout(val sizeWidth: Int, val deltaWidth: Int, val lead: Int, val changesAt: Int?, val width: Int)

/** The texts of a tree line: its [size], [delta], [path] (connectors and name) and [detail] (what else changed). */
private class TreeCells(val size: String, val delta: String, val path: String, val detail: String)

/** A line of the tree: marker, size, delta, the connectors and name of [row] and what else changed. */
private fun treeLine(row: FileTreeRow, cells: TreeCells, layout: TreeLayout): String {
    val path = cells.path
    val entry = row.entry
    val style = entry?.let { changeStyle(it.change) } ?: { text: String -> gray(text) }
    val name = path.drop(row.prefix.length)
    val text = StringBuilder()
    text.append(style(entry?.let { changeMarker(it.change) } ?: " ")).append(' ')
    text.append(cells.size.padStart(layout.sizeWidth)).append("  ")
    if (layout.deltaWidth > 0) text.append(deltaStyle(entry?.delta ?: 0L)(cells.delta.padStart(layout.deltaWidth))).append("  ")
    text.append(gray(row.prefix)).append(if (entry?.type == "dir") bold(style(name)) else style(name))
    if (cells.detail.isNotEmpty()) {
        val changesAt = layout.changesAt
        val aligned = changesAt != null && path.length + 2 <= changesAt
        val pad = if (aligned) changesAt - path.length else 2
        val room = layout.width - layout.lead - path.length - pad
        if (room >= MIN_TREE_CHANGES) text.append(" ".repeat(pad)).append(gray(ellipsize(cells.detail, room)))
    }
    return text.toString()
}

/** The size of a tree line: B's (A's for a removed path), a directory's total; none for a symlink or other type. */
private fun treeSize(entry: FileDiffEntry): String = when {
    entry.type != "file" && entry.type != "dir" -> ""
    entry.change == FileChange.REMOVED -> ProgressRenderer.formatBytes(entry.sizeA ?: 0)
    else -> ProgressRenderer.formatBytes(entry.sizeB ?: entry.sizeA ?: 0)
}

/** What else changed in a tree line (mode, link, type, content) and the changed paths below it that are not drawn. */
private fun treeDetail(entry: FileDiffEntry, hidden: Int): String = buildList {
    val target = when (entry.change) {
        FileChange.ADDED -> entry.linkB
        FileChange.REMOVED -> entry.linkA
        else -> null
    }
    target?.let { add("$ARROW ${clean(it)}") }
    entry.changed.filter { it != "size" && it != CHILDREN_CHANGED }.forEach { attribute ->
        add(
            when (attribute) {
                "mode" -> "mode ${entry.modeA} $ARROW ${entry.modeB}"
                "owner" -> "owner ${entry.ownerA} $ARROW ${entry.ownerB}"
                "link" -> linkChange(entry.linkA?.let(::clean), entry.linkB?.let(::clean))
                else -> attribute
            },
        )
    }
    if (isEmptyDirectory(entry, hidden)) add("empty")
    if (hidden > 0) {
        add(
            when (entry.change) {
                FileChange.MODIFIED -> "$hidden ${if (hidden == 1) "change" else "changes"} below"
                else -> "$hidden ${if (hidden == 1) "entry" else "entries"}"
            },
        )
    }
}.joinToString(" · ")

/**
 * `link …/16/bin/psql → …/17/bin/psql`: the targets of a changed symlink without the directories they share, so the
 * part that changed fits a line.
 */
internal fun linkChange(a: String?, b: String?): String {
    if (a == null || b == null) return "link ${a ?: NONE} $ARROW ${b ?: NONE}"
    val partsA = a.split('/')
    val partsB = b.split('/')
    var shared = 0
    while (shared < minOf(partsA.size, partsB.size) - 1 && partsA[shared] == partsB[shared]) shared++
    // only worth it when it saves more than the `…/` it adds
    if (partsA.take(shared).joinToString("/").length <= 2) return "link $a $ARROW $b"
    return "link …/${partsA.drop(shared).joinToString("/")} $ARROW …/${partsB.drop(shared).joinToString("/")}"
}

/** Whether [entry] is a directory added or removed with nothing in it. */
private fun isEmptyDirectory(entry: FileDiffEntry, hidden: Int): Boolean =
    entry.type == "dir" && entry.change != FileChange.MODIFIED && (entry.entries ?: 1) <= 1 && hidden == 0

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
