package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.FsLsOutput
import de.cmdjulian.kirc.cli.service.modeString
import de.cmdjulian.kirc.cli.service.owner

/**
 * The rich view of `analyze -t files`: the image, the paths and the layer listed, then the paths in a table (mode,
 * owner, size, path, link target); a directory listing is drawn as a tree with each directory's total size.
 * Directories are blue, symlinks cyan; [limitOption] names the option that raises a truncated listing.
 */
internal fun renderFiles(output: FsLsOutput, limitOption: String = "--limit", view: ReportView = ReportView()): String {
    view.section("Files")
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(output.image))} ${gray("(${clean(output.platform)})")}",
            "Paths" to clean(output.directory ?: output.glob) + output.resolvedGlob?.let { gray(" (resolved: ${clean(it)})") }.orEmpty(),
            "Layer" to (output.layer?.let { "$it only" } ?: "final filesystem"),
            "Size" to ProgressRenderer.formatBytes(totalSize(output)),
        ),
    )
    view.section("Paths (${output.entries.size}${if (output.truncated) "+" else ""})")
    if (output.entries.isEmpty()) {
        view.line(yellow("no paths match ${clean(output.glob)}"))
        return view.text()
    }
    val columns = listOfNotNull(
        TableColumn("Mode", whole = true, style = { gray(it) }),
        TableColumn("Owner", whole = true, style = { gray(it) }),
        TableColumn("Size", whole = true, right = true),
        TableColumn("Path", preserveSpaces = output.directory != null),
        TableColumn("Link", secondary = true, style = { cyan(it) }).takeIf { output.entries.any { entry -> entry.linkTarget != null } },
    )
    val names = treeNames(output)
    view.table(
        columns,
        output.entries.mapIndexed { index, entry ->
            listOf(
                entry.modeString(),
                entry.owner(),
                if (entry.type == "directory" && output.directory == null) "" else ProgressRenderer.formatBytes(entry.size),
                names[index],
                entry.linkTarget?.let { "→ ${clean(it)}" }.orEmpty(),
            ).take(columns.size)
        },
        rowStyle = { row, column, text ->
            val type = output.entries[row].type
            when {
                column != PATH_COLUMN -> text
                type == "directory" -> bold(blue(text))
                type == "symlink" -> cyan(text)
                else -> text
            }
        },
    )
    if (output.truncated) view.line(yellow("more paths match; showing the first ${output.entries.size} (raise $limitOption, 0 lists all)"))
    return view.text()
}

private const val PATH_COLUMN = 3

/** The bytes of the listed files; of a tree, the totals of its top-level entries. */
private fun totalSize(output: FsLsOutput): Long {
    val directory = output.directory ?: return output.entries.filter { it.type == "file" }.sumOf { it.size }
    val prefix = directory.trimEnd('/')
    return output.entries
        .filter { it.path.substringBeforeLast('/') == prefix && (it.type == "file" || it.type == "directory") }
        .sumOf { it.size }
}

/**
 * The Path cells: full paths for a glob listing; for a tree (entries depth first) each name behind `├── `/`└── `
 * connectors and the `│` lines of its open ancestors.
 */
internal fun treeNames(output: FsLsOutput): List<String> {
    val directory = output.directory ?: return output.entries.map { clean(it.path) }
    val root = directory.trimEnd('/')
    val entries = output.entries
    // the last listed child of each directory closes its branch
    val lastChild = HashMap<String, Int>()
    entries.forEachIndexed { index, entry -> lastChild[entry.path.substringBeforeLast('/')] = index }
    val isLast = BooleanArray(entries.size) { lastChild[entries[it].path.substringBeforeLast('/')] == it }
    val lastByPath = HashMap<String, Boolean>()
    return entries.mapIndexed { index, entry ->
        lastByPath[entry.path] = isLast[index]
        val ancestors = generateSequence(entry.path.substringBeforeLast('/')) { it.substringBeforeLast('/') }
            .takeWhile { it.length > root.length }
            .toList()
            .asReversed()
        val lines = ancestors.joinToString("") { if (lastByPath[it] != false) "    " else "│   " }
        val name = clean(entry.path.substringAfterLast('/'))
        lines + (if (isLast[index]) "└── " else "├── ") + name
    }
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
