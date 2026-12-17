package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.BorderType
import com.github.ajalt.mordant.rendering.OverflowWrap
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.Whitespace
import com.github.ajalt.mordant.rendering.Widget
import com.github.ajalt.mordant.table.Borders
import com.github.ajalt.mordant.table.ColumnWidth
import com.github.ajalt.mordant.table.TableBuilder
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Padding

/** The terminal of stdout; a pipe or CI log has no size to detect, so like other tools it follows `COLUMNS` there. */
internal val stdoutTerminal: Terminal by lazy { Terminal(nonInteractiveWidth = columnsWidth(System::getenv)) }

/**
 * A column of a fitted table: its [header], the [style] of its cells, and how it gets its width: a [whole] column keeps
 * its full width, a [secondary] one (a list such as sample tags) gets what the other columns leave.
 */
@Suppress("LongParameterList") // a column's settings, each passed by name
internal class TableColumn(
    val header: String,
    val whole: Boolean = false,
    val secondary: Boolean = false,
    val style: (String) -> String = { it },
    /** Keeps the spaces of the cells (a tree's indentation) instead of collapsing them, still wrapping. */
    val preserveSpaces: Boolean = false,
    /** The most lines a wrapped cell takes, the last one cut with `…` (0: no cap); `--json` has the full text. */
    val maxLines: Int = 0,
    /** Aligns the cells (sizes, percentages) to the right; for a [whole] column. */
    val right: Boolean = false,
    /** The widest the column gets from its content, so a long cell wraps instead of taking the room of others. */
    val maxWidth: Int = Int.MAX_VALUE,
)

/** The left and right padding of a table cell, which Mordant adds to a fixed column width. */
private const val CELL_PADDING = 2

/** The indentation of a section's content under its ruler. */
private const val CONTENT_INDENT = 2

/** The narrowest content a section is rendered for, also on a tiny terminal. */
private const val MIN_CONTENT_WIDTH = 40

/** The width of the label column of [ReportView.keyValues]. */
private const val LABEL_WIDTH = 12

/**
 * The width of a report on [terminal]: the whole terminal's (or `COLUMNS` in a pipe), so wide tables get the room a
 * wide terminal has. Section rulers span it, and tables and key-value blocks fill it with their indentation, so every
 * part of a report ends at the same column.
 */
internal fun reportWidth(terminal: Terminal): Int = terminal.size.width.coerceAtLeast(MIN_CONTENT_WIDTH + CONTENT_INDENT)

/** The content width of a section on [terminal]: the [reportWidth] without the indentation. */
internal fun contentWidth(terminal: Terminal): Int = reportWidth(terminal) - CONTENT_INDENT

/**
 * A table with a rule under the header and no other borders, the style of all section tables. Column [expand] (the
 * last one) takes the width the others leave, so the table and the rule under its header fill the width it is
 * rendered at, the [contentWidth] of a section, like the section's ruler; a table with fixed widths (see
 * [fillWidth]) leaves it `null`.
 */
internal fun sectionTable(expand: Int? = null, init: TableBuilder.() -> Unit): Widget = table {
    borderType = BorderType.SQUARE
    tableBorders = Borders.NONE
    cellBorders = Borders.NONE
    borderStyle = gray
    init()
    if (expand != null) column(expand) { width = ColumnWidth.Expand() }
    header {
        cellBorders = Borders.BOTTOM
    }
}

/**
 * [widths] (cell padding excluded) with what they leave of [available] added to the last one, so a table of fixed
 * column widths fills the section like its ruler.
 */
internal fun fillWidth(widths: List<Int>, available: Int): List<Int> {
    val slack = available - widths.sum()
    return if (slack <= 0 || widths.isEmpty()) widths else widths.dropLast(1) + (widths.last() + slack)
}

/**
 * A [sectionTable] of [cells] (plain text, one list per row) whose columns fit [width]: the [TableColumn.whole] columns
 * keep their full width, the others share the rest (see [fitColumnWidths]) and wrap at spaces, `/` and `-` (see
 * [wrapCell]), inside a word only when the word is wider than its column, at most [TableColumn.maxLines] lines. Nothing
 * is dropped, also not at the 80 columns of a pipe. [rowStyle] styles each line of a cell on top of its column's style.
 */
internal fun fittedTable(
    columns: List<TableColumn>,
    cells: List<List<String>>,
    caption: String?,
    width: Int,
    rowStyle: (row: Int, column: Int, text: String) -> String = { _, _, text -> text },
): Widget {
    val natural = naturalWidths(columns, cells)
    val available = width - CELL_PADDING * columns.size
    val fitted = fitColumnWidths(
        natural,
        whole = columns.indices.filter { columns[it].whole }.toSet(),
        secondary = columns.indices.filter { columns[it].secondary }.toSet(),
        available = available,
    )
    val widths = fillWidth(fitted, available)
    fun lines(column: Int, text: String): List<String> {
        val spec = columns[column]
        return when {
            spec.whole && spec.right -> listOf(text.padStart(natural[column]))
            spec.whole -> listOf(text)
            else -> wrapCell(text, widths[column], spec.maxLines, keepIndent = spec.preserveSpaces)
        }
    }
    return sectionTable {
        columns.forEachIndexed { i, column ->
            column(i) {
                // fixed, each with its own priority: Mordant splits the width of a priority among its columns by
                // float shares, which can move a character from one fixed column to another
                this.width = ColumnWidth(priority = columns.size - i, width = widths[i])
                // the cells are wrapped here already, Mordant keeps their lines
                whitespace = Whitespace.PRE
            }
        }
        header { rowFrom(columns.mapIndexed { i, column -> lines(i, column.header).joinToString("\n") { bold(it) } }) }
        body {
            cells.forEachIndexed { r, row ->
                rowFrom(row.mapIndexed { i, text -> lines(i, text).joinToString("\n") { rowStyle(r, i, columns[i].style(it)) } })
            }
        }
        if (caption != null) captionBottom(yellow(caption))
    }
}

/** The width each of [columns] needs for its header and [cells], at most its [TableColumn.maxWidth]. */
internal fun naturalWidths(columns: List<TableColumn>, cells: List<List<String>>): List<Int> = columns.mapIndexed { i, column ->
    minOf(column.maxWidth, maxOf(column.header.length, cells.maxOfOrNull { it[i].length } ?: 0)).coerceAtLeast(column.header.length)
}

/**
 * [text] in lines of at most [width] characters: broken after spaces, after a `/` and after a `-` inside a word, and
 * inside a word only when it alone is wider than [width]. With [maxLines] (0: no cap) the lines after it are left out
 * and the last shown ends with `…`. Runs of spaces collapse to one, unless [keepIndent], which keeps the spaces (a
 * tree's indentation); line breaks in [text] are kept.
 */
internal fun wrapCell(text: String, width: Int, maxLines: Int = 0, keepIndent: Boolean = false): List<String> {
    val limit = width.coerceAtLeast(1)
    val lines = text.split('\n').flatMap { paragraph -> wrapParagraph(paragraph, limit, keepIndent) }
    if (maxLines <= 0 || lines.size <= maxLines) return lines
    val last = lines[maxLines - 1].trimEnd()
    // cut at a space where one is in the second half of the line, so no word is cut
    val space = last.lastIndexOf(' ', limit - 1)
    val cut = when {
        last.length < limit -> "$last…"
        space > limit / 2 -> last.take(space) + "…"
        else -> last.take(limit - 1) + "…"
    }
    return lines.take(maxLines - 1) + cut
}

private fun wrapParagraph(paragraph: String, width: Int, keepIndent: Boolean): List<String> {
    val indent = if (keepIndent) paragraph.takeWhile { it == ' ' } else ""
    // runs of spaces collapse, as in Mordant's normal whitespace, except a tree's indentation
    val body = if (keepIndent) paragraph.drop(indent.length) else paragraph.trim().replace(SPACES, " ")
    if (indent.length + body.length <= width) return listOf(indent + body)
    val lines = ArrayList<String>()
    val line = StringBuilder(indent)
    for (token in breakTokens(body)) {
        if (line.isNotBlank() && line.length + token.trimEnd().length > width) {
            lines += line.toString().trimEnd()
            line.setLength(0)
        }
        var rest = if (line.isBlank()) token.trimStart() else token
        // a word wider than a line is cut where the line ends
        while (rest.trimEnd().length > width - line.length) {
            val room = (width - line.length).coerceAtLeast(1)
            line.append(rest.take(room))
            lines += line.toString().trimEnd()
            line.setLength(0)
            rest = rest.drop(room).trimStart()
        }
        line.append(rest)
    }
    if (line.isNotBlank()) lines += line.toString().trimEnd()
    return lines
}

private val SPACES = Regex(" {2,}")

/**
 * A key-value [value] wrapped to [width]: a plain one at spaces, `/` and `-` (see wrapCell), a styled one like it with
 * its styles kept (see [wrapStyled]); runs of spaces collapse to one, as Mordant's normal whitespace does.
 */
private fun wrappedValue(value: String, width: Int): String = if ('\u001B' in value) {
    wrapStyled(value.replace(SPACES, " "), width)
} else {
    wrapCell(value, width).joinToString("\n")
}

/**
 * [text], which may hold ANSI styles (SGR codes, OSC 8 hyperlinks), with line breaks so no line shows more than [width]
 * characters: broken where [wrapCell] breaks (after spaces, `/` and `-` inside a word), inside a word only when it is
 * wider than [width]. The escape sequences stay where they are, so a style or link spans its wrapped lines; the spaces
 * a line ends with are dropped. Line breaks in [text] are kept.
 */
internal fun wrapStyled(text: String, width: Int): String =
    text.split('\n').joinToString("\n") { wrapStyledLine(it, width.coerceAtLeast(1)) }

private fun wrapStyledLine(text: String, width: Int): String {
    // the visible characters and where each stands in text
    val plain = StringBuilder()
    val origin = ArrayList<Int>()
    var i = 0
    while (i < text.length) {
        if (text[i] == '\u001B') {
            i = escapeEnd(text, i)
        } else {
            plain.append(text[i])
            origin += i
            i++
        }
    }
    if (plain.length <= width) return text
    val cuts = HashSet<Int>()
    var lineLength = 0
    var position = 0
    for (token in breakTokens(plain.toString())) {
        val visible = token.trimEnd().length
        if (lineLength > 0 && lineLength + visible > width) {
            cuts += position
            lineLength = 0
        }
        var offset = 0
        // a word wider than a line is cut where the line ends
        while (lineLength + visible - offset > width) {
            offset += (width - lineLength).coerceAtLeast(1)
            cuts += position + offset
            lineLength = 0
        }
        lineLength += token.length - offset
        position += token.length
    }
    val dropped = HashSet<Int>()
    for (cut in cuts) {
        var j = cut
        while (j > 0 && plain[j - 1] == ' ') dropped += --j
    }
    val out = StringBuilder(text.length + cuts.size)
    var next = 0
    for (index in text.indices) {
        if (next < origin.size && origin[next] == index) {
            if (next in cuts) out.append('\n')
            if (next !in dropped) out.append(text[index])
            next++
        } else {
            out.append(text[index])
        }
    }
    return out.toString()
}

/** The index after the escape sequence starting at [start] of [text]: a CSI (`ESC [ … final`) or an OSC (`ESC ] … BEL/ST`). */
private fun escapeEnd(text: String, start: Int): Int {
    val kind = text.getOrNull(start + 1)
    var i = start + 2
    when (kind) {
        '[' -> {
            while (i < text.length && text[i].code !in CSI_FINAL) i++
            return (i + 1).coerceAtMost(text.length)
        }

        ']' -> {
            while (i < text.length) {
                if (text[i] == '\u0007') return i + 1
                if (text[i] == '\u001B' && text.getOrNull(i + 1) == '\\') return i + 2
                i++
            }
            return text.length
        }

        else -> return (start + 2).coerceAtMost(text.length)
    }
}

/** The final bytes of a CSI escape sequence. */
private val CSI_FINAL = 0x40..0x7E

/** [text] cut after each run of spaces, each `/` and each `-` between two letters or digits: where a line may break. */
private fun breakTokens(text: String): List<String> {
    val tokens = ArrayList<String>()
    var start = 0
    for (i in text.indices) {
        val c = text[i]
        val next = text.getOrNull(i + 1)
        val breakAfter = when (c) {
            ' ' -> next != ' '
            '/' -> next != null && next != '/' && next != ' '
            '-' -> next != null && next.isLetterOrDigit() && text.getOrNull(i - 1)?.isLetterOrDigit() == true
            else -> false
        }
        if (breakAfter) {
            tokens += text.substring(start, i + 1)
            start = i + 1
        }
    }
    if (start < text.length) tokens += text.substring(start)
    return tokens
}

/** The title line of a section: `══ Title ═════`, as wide as the [reportWidth] of [terminal]. */
internal fun sectionTitleLine(title: String, terminal: Terminal): String {
    val lineWidth = reportWidth(terminal)
    val prefix = "══ "
    val suffixLen = (lineWidth - prefix.length - title.length - 1).coerceAtLeast(4)
    return "${gray(prefix)}${bold(cyan(title))} ${gray("═".repeat(suffixLen))}"
}

/**
 * Builds a rich report (section titles, fitted tables, key-value blocks) in the style of `inspect` as text for
 * [terminal]: colored on a color terminal, plain in a pipe, and as wide as the terminal (or `COLUMNS`). Callers pass
 * sanitized strings ([sanitizeForTerminal]) for everything an image or registry supplied.
 */
internal class ReportView(private val terminal: Terminal = stdoutTerminal) {
    private val out = StringBuilder()

    /** Whether the output shows colors; when not, markers such as `✔` carry the meaning alone. */
    val colored: Boolean get() = terminal.terminalInfo.ansiLevel != AnsiLevel.NONE

    /** The content width of a section. */
    val width: Int get() = contentWidth(terminal)

    /** A line of (possibly styled) [text], indented by two spaces when [indent]. */
    fun line(text: String = "", indent: Boolean = true) {
        val rendered = terminal.render(text, whitespace = Whitespace.PRE)
        for (part in rendered.lines()) {
            val trimmed = part.trimEnd()
            out.append(if (trimmed.isEmpty() || !indent) trimmed else "  $trimmed").append('\n')
        }
    }

    /** A section title, after a blank line (none before the first section). */
    fun section(title: String) {
        if (out.isNotEmpty()) out.append('\n')
        out.append(terminal.render(sectionTitleLine(title, terminal), whitespace = Whitespace.PRE).trimEnd()).append('\n')
    }

    /** [widget] rendered at the section width, indented by two spaces. */
    fun widget(widget: Widget) {
        val scoped = Terminal(
            ansiLevel = terminal.terminalInfo.ansiLevel,
            width = width,
            interactive = false,
            hyperlinks = terminal.terminalInfo.ansiHyperLinks,
        )
        for (part in scoped.render(widget).lines()) {
            val trimmed = part.trimEnd()
            out.append(if (trimmed.isEmpty()) "" else "  $trimmed").append('\n')
        }
    }

    /** A [fittedTable] of [cells] under [columns]. */
    fun table(
        columns: List<TableColumn>,
        cells: List<List<String>>,
        caption: String? = null,
        rowStyle: (row: Int, column: Int, text: String) -> String = { _, _, text -> text },
    ) = widget(fittedTable(columns, cells, caption, width, rowStyle))

    /**
     * Labels (gray, fixed width) and their values (wrapping), one pair per row; pairs with an empty value are left out.
     */
    fun keyValues(rows: List<Pair<String, String>>) {
        val shown = rows.filter { it.second.isNotEmpty() }
        if (shown.isEmpty()) return
        widget(
            table {
                tableBorders = Borders.NONE
                cellBorders = Borders.NONE
                padding = Padding(top = 0, right = 2, bottom = 0, left = 0)
                column(0) {
                    width = ColumnWidth.Fixed(LABEL_WIDTH)
                    whitespace = Whitespace.NOWRAP
                }
                column(1) {
                    whitespace = Whitespace.NORMAL
                    overflowWrap = OverflowWrap.BREAK_WORD
                }
                // a plain value wraps at spaces, `/` and `-` (see wrapCell); a styled one is left to Mordant
                val valueWidth = width - LABEL_WIDTH - 2 * CELL_PADDING
                body {
                    for ((label, value) in shown) {
                        row {
                            cell(gray(label))
                            cell(wrappedValue(value, valueWidth)) { whitespace = Whitespace.PRE }
                        }
                    }
                }
            },
        )
    }

    /** The report so far. */
    fun text(): String = out.toString()
}
