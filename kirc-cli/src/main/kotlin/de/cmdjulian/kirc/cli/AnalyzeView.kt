package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.FsLsOutput
import de.cmdjulian.kirc.cli.service.modeString

/**
 * The rich view of `analyze -t files`: the image, the glob and the layer listed, then the paths in a table (mode, size,
 * path, link target). Directories are blue, symlinks cyan; [limitOption] names the option that raises a truncated
 * listing.
 */
internal fun renderFiles(output: FsLsOutput, limitOption: String = "--limit", view: ReportView = ReportView()): String {
    view.section("Files")
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(output.image))} ${gray("(${clean(output.platform)})")}",
            "Paths" to clean(output.glob) + output.resolvedGlob?.let { gray(" (resolved: ${clean(it)})") }.orEmpty(),
            "Layer" to (output.layer?.let { "$it only" } ?: "final filesystem"),
            "Size" to ProgressRenderer.formatBytes(output.entries.filter { it.type == "file" }.sumOf { it.size }),
        ),
    )
    view.section("Paths (${output.entries.size}${if (output.truncated) "+" else ""})")
    if (output.entries.isEmpty()) {
        view.line(yellow("no paths match ${clean(output.glob)}"))
        return view.text()
    }
    val columns = listOfNotNull(
        TableColumn("Mode", whole = true, style = { gray(it) }),
        TableColumn("Size", whole = true),
        TableColumn("Path"),
        TableColumn("Link", secondary = true, style = { cyan(it) }).takeIf { output.entries.any { entry -> entry.linkTarget != null } },
    )
    view.table(
        columns,
        output.entries.map { entry ->
            listOf(
                entry.modeString(),
                if (entry.type == "directory") "" else ProgressRenderer.formatBytes(entry.size),
                clean(entry.path),
                entry.linkTarget?.let { "→ ${clean(it)}" }.orEmpty(),
            ).take(columns.size)
        },
        rowStyle = { row, column, text ->
            val type = output.entries[row].type
            when {
                column != 2 -> text
                type == "directory" -> bold(blue(text))
                type == "symlink" -> cyan(text)
                else -> text
            }
        },
    )
    if (output.truncated) view.line(yellow("more paths match; showing the first ${output.entries.size} (raise $limitOption, 0 lists all)"))
    return view.text()
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
