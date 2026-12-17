package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.output.MordantMarkdownHelpFormatter
import com.github.ajalt.mordant.markdown.Markdown
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.Whitespace
import com.github.ajalt.mordant.rendering.Widget
import com.github.ajalt.mordant.table.verticalLayout
import com.github.ajalt.mordant.widgets.Text

/** An image location kirc reads or writes, a row of the help's Locations table (see [locationsEpilog]). */
internal enum class Location(val syntax: String, val target: String, val example: String) {
    REGISTRY("(none) / docker://", "Remote OCI/Docker registry", "alpine:3.21"),
    OCI("./dir / oci:", "Local OCI image layout directory (oci:path:tag picks a tag)", "oci:./alpine-layout"),
    DIR("dir:", "Plain directory (manifest.json + blobs)", "dir:/tmp/alpine-dir"),
    ARCHIVE("*.tar / archive:", "Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst, - for stdio)", "alpine.tar.gz"),
    TYPED_ARCHIVE("docker-archive: / oci-archive:", "Image archive in docker / oci format", "oci-archive:alpine.tar"),
    DAEMON("docker-daemon:", "Local Docker daemon", "docker-daemon:alpine:3.21"),
}

/**
 * The `Locations` table of a command's help listing [locations], one shared table for all commands so they spell the
 * locations alike; [note] follows the heading (e.g. how unprefixed paths are told apart).
 */
internal fun locationsEpilog(vararg locations: Location, note: String? = null): String = buildString {
    append("**Locations:**")
    if (note != null) append(' ').append(note)
    append("\n\n| Prefix / Syntax | Target | Example |\n|---|---|---|\n")
    for (location in locations) append("| ${location.syntax} | ${location.target} | ${location.example} |\n")
}

/** The locations of the commands that read an image's content (registry, `oci:`, archives, `docker-daemon:`). */
internal val CONTENT_LOCATIONS_EPILOG: String =
    locationsEpilog(Location.REGISTRY, Location.OCI, Location.DIR, Location.ARCHIVE, Location.TYPED_ARCHIVE, Location.DAEMON)

/**
 * The help formatter of kirc: Markdown like Clikt's, but the epilog's tables and `Examples:` blocks are laid out at the
 * terminal's width (or `COLUMNS` in a pipe) in the style of the reports, wrapping between words and never cutting an
 * example in the middle (Mordant's Markdown boxes them at a fixed width and cuts what does not fit).
 */
internal class KircHelpFormatter(context: Context) : MordantMarkdownHelpFormatter(context, showDefaultValues = true) {
    init {
        // help follows the terminal's width, or COLUMNS in a pipe, like the reports; set only when help is shown, since
        // creating a terminal probes it natively, which a JVM without --enable-native-access warns about on stderr
        context.data.putIfAbsent(Context.TERMINAL_KEY, stdoutTerminal)
    }

    override fun renderEpilog(epilog: String): Widget {
        val width = context.terminal.size.width.coerceAtLeast(MIN_HELP_WIDTH)
        val widgets = epilogBlocks(epilog).map { block ->
            when (block) {
                is EpilogBlock.Table -> fittedTable(block.columns, block.rows, caption = null, width = width)
                is EpilogBlock.Examples -> Text(examplesText(block, width), whitespace = Whitespace.PRE)
                is EpilogBlock.Prose -> Markdown(block.markdown, showHtml = true)
            }
        }
        return verticalLayout {
            spacing = 1
            cellsFrom(widgets)
        }
    }
}

/** A part of a help epilog: Markdown prose, a pipe table, or a fenced block of examples. */
internal sealed interface EpilogBlock {
    data class Prose(val markdown: String) : EpilogBlock

    data class Table(val columns: List<TableColumn>, val rows: List<List<String>>) : EpilogBlock

    /** A fenced block: an optional [title] line (`Examples:`), then commands with what they do. */
    data class Examples(val title: String?, val entries: List<Pair<String, String>>) : EpilogBlock
}

/** The headers of the table columns that hold commands or examples, which are kept whole. */
private val WHOLE_HEADERS = setOf("Example", "Command")

/** [epilog] (Markdown) cut into its blocks: pipe tables, fenced blocks and the prose between them. */
internal fun epilogBlocks(epilog: String): List<EpilogBlock> {
    val blocks = ArrayList<EpilogBlock>()
    val prose = ArrayList<String>()
    fun flushProse() {
        val text = prose.joinToString("\n").trim()
        if (text.isNotEmpty()) blocks += EpilogBlock.Prose(text)
        prose.clear()
    }
    val lines = epilog.lines()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        when {
            line.trimStart().startsWith("|") -> {
                flushProse()
                val table = ArrayList<String>()
                while (i < lines.size && lines[i].trimStart().startsWith("|")) table += lines[i++]
                blocks += parseTable(table)
            }

            line.trimStart().startsWith("```") -> {
                flushProse()
                val fenced = ArrayList<String>()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) fenced += lines[i++]
                i++
                blocks += parseExamples(fenced)
            }

            else -> {
                prose += line
                i++
            }
        }
    }
    flushProse()
    return blocks
}

private fun parseTable(lines: List<String>): EpilogBlock.Table {
    val rows = lines.map { line -> line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim().removeSurrounding("`") } }
        .filterNot { row -> row.all { cell -> cell.isNotEmpty() && cell.all { it == '-' || it == ':' } } }
    val header = rows.first()
    val columns = header.map { name ->
        TableColumn(name, whole = name in WHOLE_HEADERS, style = if (name in WHOLE_HEADERS) ({ bold(it) }) else ({ it }))
    }
    return EpilogBlock.Table(columns, rows.drop(1).map { row -> List(header.size) { row.getOrElse(it) { "" } } })
}

/** A run of two or more spaces between an example's command and its description. */
private val DESCRIPTION_GAP = Regex(""" {2,}""")

private fun parseExamples(lines: List<String>): EpilogBlock.Examples {
    val content = lines.filter { it.isNotBlank() }
    val title = content.firstOrNull()?.trim()?.takeIf { it.endsWith(":") }
    val entries = ArrayList<Pair<String, String>>()
    var pending = ""
    for (raw in content.drop(if (title != null) 1 else 0)) {
        val line = raw.trim()
        val gap = DESCRIPTION_GAP.findAll(line).lastOrNull()
        val (command, description) = if (gap != null) line.take(gap.range.first) to line.drop(gap.range.last + 1) else line to ""
        // a command continued on the next line (ending with \) is joined into one
        if (command.endsWith("\\") && description.isEmpty()) {
            pending += command.removeSuffix("\\").trim() + " "
            continue
        }
        entries += (pending + command) to description
        pending = ""
    }
    if (pending.isNotBlank()) entries += pending.trim() to ""
    return EpilogBlock.Examples(title, entries)
}

/**
 * The examples of [block] in two columns [width] wide: the commands, then what they do, wrapped between words. A
 * command too long for its column gets lines of its own, its description on the next line, so none is cut.
 */
internal fun examplesText(block: EpilogBlock.Examples, width: Int): String = buildString {
    block.title?.let { append(bold(it)).append('\n') }
    // the commands share a column as wide as the longest that fits 3/5 of the width; longer ones get lines of their own
    val widest = width * COMMAND_SHARE / SHARES
    val commandWidth = block.entries.map { it.first.length }.filter { it <= widest }.maxOrNull() ?: widest
    val descriptionWidth = width - EXAMPLE_INDENT - commandWidth - EXAMPLE_GAP
    for ((command, description) in block.entries) {
        val fits = command.length <= commandWidth && (description.isEmpty() || descriptionWidth >= MIN_DESCRIPTION_WIDTH)
        if (fits) {
            val described = if (description.isEmpty()) listOf("") else wrapCell(description, descriptionWidth)
            described.forEachIndexed { i, text ->
                val left = if (i == 0) command else ""
                append(" ".repeat(EXAMPLE_INDENT)).append(left.padEnd(commandWidth))
                if (text.isNotEmpty()) append(" ".repeat(EXAMPLE_GAP)).append(text)
                append('\n')
            }
        } else {
            // a command of several lines indents its continuation, the description a step further
            wrapCell(command, width - CONTINUATION_INDENT).forEachIndexed { i, line ->
                append(" ".repeat(if (i == 0) EXAMPLE_INDENT else CONTINUATION_INDENT)).append(line).append('\n')
            }
            if (description.isNotEmpty()) {
                wrapCell(description, width - DESCRIPTION_INDENT).forEach { append(" ".repeat(DESCRIPTION_INDENT)).append(it).append('\n') }
            }
        }
    }
}.trimEnd('\n').lines().joinToString("\n") { it.trimEnd() }

private const val EXAMPLE_INDENT = 2
private const val EXAMPLE_GAP = 3
private const val CONTINUATION_INDENT = 4
private const val COMMAND_SHARE = 3
private const val SHARES = 5
private const val DESCRIPTION_INDENT = 6
private const val MIN_DESCRIPTION_WIDTH = 16

/** The narrowest help is laid out for, also on a tiny terminal. */
private const val MIN_HELP_WIDTH = 40
