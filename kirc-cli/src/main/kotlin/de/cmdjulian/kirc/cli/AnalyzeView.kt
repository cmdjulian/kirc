package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.FsEntryOutput
import de.cmdjulian.kirc.cli.service.FsLsOutput
import de.cmdjulian.kirc.cli.service.modeString
import de.cmdjulian.kirc.cli.service.owner

/**
 * The rich view of `analyze files`: the image, the paths and the layer listed with the size of all files below the
 * directory (or matching the glob), then the paths in a table (mode, owner, size, path, link target); a directory
 * listing is drawn as a tree with each directory's total size and, where the per-directory limit left entries out, a
 * `… N more` row closing that directory. Directories are blue, symlinks cyan; [limitOption] names the option that raises
 * the limit.
 */
internal fun renderFiles(output: FsLsOutput, limitOption: String = "--limit", view: ReportView = ReportView()): String {
    view.section("Files")
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(output.image))} ${gray("(${clean(output.platform)})")}",
            "Paths" to clean(output.directory ?: output.glob) + output.resolvedGlob?.let { gray(" (resolved: ${clean(it)})") }.orEmpty(),
            "Layer" to (output.layer?.let { "$it only" } ?: "final filesystem"),
            "Size" to
                ProgressRenderer.formatBytes(output.totalSize) +
                gray(if (output.directory != null) " (all files below)" else " (all matches)"),
        ),
    )
    val shown = if (output.entries.size < output.total) "${output.entries.size} of ${output.total}" else "${output.total}"
    view.section("Paths ($shown)")
    if (output.entries.isEmpty()) {
        view.line(yellow("no paths match ${clean(output.glob)}"))
        return view.text()
    }
    val rows = fileRows(output)
    val columns = listOfNotNull(
        TableColumn("Mode", whole = true, style = { gray(it) }),
        TableColumn("Owner", whole = true, style = { gray(it) }),
        TableColumn("Size", whole = true, right = true),
        TableColumn("Path", preserveSpaces = output.directory != null),
        TableColumn("Link", secondary = true, style = { cyan(it) }).takeIf { output.entries.any { entry -> entry.linkTarget != null } },
    )
    val names = treeNames(rows.map { it.path }, output.directory)
    view.table(
        columns,
        rows.mapIndexed { index, row ->
            val entry = row.entry
            if (entry == null) {
                listOf("", "", ProgressRenderer.formatBytes(row.moreSize), names[index] + "… ${row.more} more", "").take(columns.size)
            } else {
                listOf(
                    entry.modeString(),
                    entry.owner(),
                    if (entry.type == "directory" && output.directory == null) "" else ProgressRenderer.formatBytes(entry.size),
                    names[index] + clean(entry.path.substringAfterLast('/').takeIf { output.directory != null } ?: entry.path),
                    entry.linkTarget?.let { "→ ${clean(it)}" }.orEmpty(),
                ).take(columns.size)
            }
        },
        rowStyle = { row, column, text ->
            val type = rows[row].entry?.type
            when {
                type == null -> gray(text)
                column != PATH_COLUMN -> text
                type == "directory" -> bold(blue(text))
                type == "symlink" -> cyan(text)
                else -> text
            }
        },
    )
    if (output.truncated && output.directory == null) {
        view.line(yellow("more paths match; showing the first ${output.entries.size} (raise $limitOption, 0 lists all)"))
    } else if (output.truncated) {
        view.line(gray("$limitOption caps the entries listed per directory; $limitOption 0 lists all"))
    }
    return view.text()
}

private const val PATH_COLUMN = 3

/** A row of the file table: an [entry], or the [more] entries of a directory the limit left out ([moreSize] bytes). */
private class FileRow(val path: String, val entry: FsEntryOutput?, val more: Int = 0, val moreSize: Long = 0)

/**
 * The rows of [output]: its entries, and in a tree after the last listed descendant of each directory with left-out
 * entries a `… N more` row as that directory's last child.
 */
private fun fileRows(output: FsLsOutput): List<FileRow> {
    if (output.directory == null || output.omitted.isEmpty()) return output.entries.map { FileRow(it.path, it) }
    val root = output.directory.trimEnd('/')
    val omitted = output.omitted.associateBy { it.directory.trimEnd('/') }

    /** The directory [path] and its ancestors down to the listed one, deepest first. */
    fun chain(path: String): List<String> = generateSequence(path) { it.substringBeforeLast('/', "") }
        .takeWhile { it.length > root.length }
        .toList() + root
    val rows = ArrayList<FileRow>()
    output.entries.forEachIndexed { index, entry ->
        rows += FileRow(entry.path, entry)
        val next = output.entries.getOrNull(index + 1)?.path?.let(::chain).orEmpty().toSet()
        // the directories this entry closes: its own (it may be one) and the ancestors the next entry is not below
        for (directory in chain(entry.path)) {
            if (directory in next) break
            omitted[directory]?.let { rows += FileRow("$directory/\u0000more", null, it.count, it.size) }
        }
    }
    return rows
}

/**
 * The tree prefixes of [paths] (depth first) below [directory]: the `│` lines of the open ancestors and the `├── `/
 * `└── ` connector of each; empty for a glob listing, which shows full paths.
 */
internal fun treeNames(paths: List<String>, directory: String?): List<String> {
    if (directory == null) return paths.map { "" }
    val root = directory.trimEnd('/')
    // the last listed child of each directory closes its branch
    val lastChild = HashMap<String, Int>()
    paths.forEachIndexed { index, path -> lastChild[path.substringBeforeLast('/')] = index }
    val isLast = BooleanArray(paths.size) { lastChild[paths[it].substringBeforeLast('/')] == it }
    val lastByPath = HashMap<String, Boolean>()
    return paths.mapIndexed { index, path ->
        lastByPath[path] = isLast[index]
        val ancestors = generateSequence(path.substringBeforeLast('/')) { it.substringBeforeLast('/') }
            .takeWhile { it.length > root.length }
            .toList()
            .asReversed()
        ancestors.joinToString("") { if (lastByPath[it] != false) "    " else "│   " } + if (isLast[index]) "└── " else "├── "
    }
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
