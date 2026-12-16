package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold

private const val SHORT_DIGEST = 12

/**
 * The report of `diff --plain` (and of a diff whose stdout is no terminal), one section per compared type like
 * container-diff: the two images side by side, then metadata, layers, history and files, with `+` (only in B, green),
 * `−` (only in A, red) and `~` (changed, yellow) markers; image strings sanitized.
 */
internal fun renderDiff(report: DiffReport, view: ReportView = ReportView()): String {
    view.section("Images")
    view.table(
        listOf(
            TableColumn("", whole = true, style = { bold(it) }),
            TableColumn("Image", style = { bold(it) }),
            TableColumn("Platform", whole = true),
            TableColumn("Layers", whole = true),
            TableColumn("Size", whole = true),
            TableColumn("Digest", whole = true, style = { gray(it) }),
        ),
        listOf("A" to report.imageA, "B" to report.imageB).map { (label, info) ->
            listOf(
                label,
                clean(info.name),
                clean(info.platform),
                info.layers.toString(),
                ProgressRenderer.formatBytes(info.compressedSizeBytes),
                info.digest.removePrefix("sha256:").take(SHORT_DIGEST),
            )
        },
    ) { row, column, text -> if (column == 0) (if (row == 0) red(text) else green(text)) else text }
    if (report.identical) {
        view.line()
        view.line(bold(green("✔ The images are identical (same manifest digest)")))
        return view.text()
    }
    report.metadata?.let { metadataSection(it, view) }
    report.layers?.let { layersSection(it, view) }
    report.history?.let { historySection(it, view) }
    report.files?.let { filesSection(it, view) }
    return view.text()
}

private fun metadataSection(changes: List<MetadataChange>, view: ReportView) {
    view.section("Metadata (${changes.size} changed)")
    if (changes.isEmpty()) {
        view.line(gray("no differences"))
        return
    }
    val fields = changes.map { clean(it.field) }
    // field names stay on one line unless they would take more than two fifths of the width
    val wholeField = (fields.maxOfOrNull { it.length } ?: 0) <= view.width * 2 / 5
    view.table(
        listOf(TableColumn("Field", whole = wholeField, style = { bold(it) }), TableColumn("A"), TableColumn("B")),
        changes.map { listOf(clean(it.field), it.a?.let(::clean) ?: NONE, it.b?.let(::clean) ?: NONE) },
    ) { _, column, text ->
        when {
            column == 0 -> text
            text == NONE -> gray(text)
            column == 1 -> red(text)
            else -> green(text)
        }
    }
}

private fun layersSection(layers: LayersDiff, view: ReportView) {
    view.section("Layers (−${layers.onlyA} +${layers.onlyB}, ${layers.shared} shared)")
    view.keyValues(
        listOf(
            "Size" to sizeText(layers.sizeA, layers.sizeB),
            "Shared" to "${layers.shared} layers (${ProgressRenderer.formatBytes(layers.sharedBytes)})",
        ),
    )
    if (layers.rows.isEmpty()) return
    view.line()
    view.table(
        listOf(
            TableColumn("", whole = true),
            TableColumn("A", whole = true, style = { gray(it) }),
            TableColumn("B", whole = true, style = { gray(it) }),
            TableColumn("Digest", whole = true, style = { gray(it) }),
            TableColumn("Size", whole = true),
            TableColumn("Created by"),
        ),
        layers.rows.map { row ->
            listOf(
                presenceMarker(row.presence),
                row.indexA?.toString().orEmpty(),
                row.indexB?.toString().orEmpty(),
                row.digest.removePrefix("sha256:").take(SHORT_DIGEST),
                ProgressRenderer.formatBytes(row.sizeBytes),
                clean(row.command),
            )
        },
    ) { row, column, text -> if (column == 0 || column == 5) presenceStyle(layers.rows[row].presence)(text) else text }
}

private fun historySection(history: HistoryDiff, view: ReportView) {
    view.section("History (−${history.removed} +${history.added})")
    if (history.added == 0 && history.removed == 0) {
        view.line(gray("no differences (${history.stepsA} steps)"))
        return
    }
    view.table(
        listOf(TableColumn("", whole = true), TableColumn("Step")),
        history.steps.map { listOf(changeMarker(it.change), clean(it.command)) },
    ) { row, _, text -> changeStyle(history.steps[row].change)(text) }
}

private fun filesSection(files: FilesDiff, view: ReportView) {
    view.section("Files")
    val counts = buildList {
        add(green("${files.added} added"))
        add(red("${files.removed} removed"))
        add(yellow("${files.modified} modified"))
        if (files.mtimeOnly > 0) add(gray("${files.mtimeOnly} with a new mtime only"))
    }.joinToString(" ${gray("·")} ")
    view.keyValues(listOf("Size" to sizeText(files.sizeA, files.sizeB), "Changes" to counts))
    // the counts are paths; the rows roll a directory added or removed as a whole up into one row
    fileGroup(view, "Added to B (${files.added})", files.entries.filter { it.change == FileChange.ADDED }, FileChange.ADDED)
    fileGroup(view, "Removed from A (${files.removed})", files.entries.filter { it.change == FileChange.REMOVED }, FileChange.REMOVED)
    val modified = files.entries.filter { it.change == FileChange.MODIFIED }
    view.section("Changed (${files.modified})")
    if (modified.isEmpty()) {
        view.line(gray("none"))
        return
    }
    view.table(
        listOf(
            TableColumn("", whole = true, style = { yellow(it) }),
            TableColumn("Path"),
            TableColumn("Size A", whole = true),
            TableColumn("Size B", whole = true),
            TableColumn("Δ", whole = true),
            TableColumn("What changed", secondary = true, style = { gray(it) }),
        ),
        modified.map {
            listOf(
                "~",
                clean(it.path),
                ProgressRenderer.formatBytes(it.sizeA ?: 0),
                ProgressRenderer.formatBytes(it.sizeB ?: 0),
                signedBytes(it.delta),
                modifiedDetail(it),
            )
        },
    ) { row, column, text -> if (column == 4) deltaStyle(modified[row].delta)(text) else text }
}

private fun fileGroup(view: ReportView, title: String, entries: List<FileDiffEntry>, change: FileChange) {
    view.section(title)
    if (entries.isEmpty()) {
        view.line(gray("none"))
        return
    }
    view.table(
        listOf(TableColumn("", whole = true), TableColumn("Path"), TableColumn("Size", whole = true)),
        entries.map { entry ->
            val size = if (change == FileChange.ADDED) entry.sizeB else entry.sizeA
            listOf(changeMarker(change), clean(entry.path) + entriesSuffix(entry), ProgressRenderer.formatBytes(size ?: 0))
        },
    ) { _, column, text -> if (column == 2) text else changeStyle(change)(text) }
}

/** `15.4 MiB → 17.1 MiB (+1.6 MiB)`, the change red when it grew, green when it shrank. */
private fun sizeText(a: Long, b: Long): String =
    "${ProgressRenderer.formatBytes(a)} → ${ProgressRenderer.formatBytes(b)} ${deltaStyle(b - a)("(${signedBytes(b - a)})")}"

private fun deltaStyle(delta: Long): (String) -> String = when {
    delta > 0 -> { text -> red(text) }
    delta < 0 -> { text -> green(text) }
    else -> { text -> gray(text) }
}

private fun presenceMarker(presence: LayerPresence): String = when (presence) {
    LayerPresence.SHARED -> "="
    LayerPresence.ONLY_A -> "−"
    LayerPresence.ONLY_B -> "+"
}

private fun presenceStyle(presence: LayerPresence): (String) -> String = when (presence) {
    LayerPresence.SHARED -> { text -> gray(text) }
    LayerPresence.ONLY_A -> { text -> red(text) }
    LayerPresence.ONLY_B -> { text -> green(text) }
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

/** ` (5 entries)` after a directory rolled up into one row: the paths below it. */
private fun entriesSuffix(entry: FileDiffEntry): String =
    entry.entries?.let { " (${it - 1} ${if (it - 1 == 1) "entry" else "entries"})" }.orEmpty()

private fun modifiedDetail(entry: FileDiffEntry): String = entry.changed.joinToString(", ") { attribute ->
    when (attribute) {
        "mode" -> "mode ${entry.modeA} → ${entry.modeB}"
        "owner" -> "owner ${entry.ownerA} → ${entry.ownerB}"
        "link" -> "link ${entry.linkA?.let(::clean) ?: NONE} → ${entry.linkB?.let(::clean) ?: NONE}"
        else -> attribute
    }
}

private const val NONE = "(none)"

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
