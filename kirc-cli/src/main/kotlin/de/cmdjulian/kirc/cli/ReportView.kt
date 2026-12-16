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
internal class TableColumn(
    val header: String,
    val whole: Boolean = false,
    val secondary: Boolean = false,
    val style: (String) -> String = { it },
    /** Keeps the spaces of the cells (a tree's indentation) instead of collapsing them, still wrapping. */
    val preserveSpaces: Boolean = false,
)

/** The left and right padding of a table cell, which Mordant adds to a fixed column width. */
private const val CELL_PADDING = 2

/** The widest a report gets, also on a wider terminal: its rulers, tables and key-value blocks all end here. */
internal const val MAX_REPORT_WIDTH = 120

/** The indentation of a section's content under its ruler. */
private const val CONTENT_INDENT = 2

/** The narrowest content a section is rendered for, also on a tiny terminal. */
private const val MIN_CONTENT_WIDTH = 40

/** The width of the label column of [ReportView.keyValues]. */
private const val LABEL_WIDTH = 12

/**
 * The width of a report on [terminal]: the terminal's, at most [MAX_REPORT_WIDTH] columns. Section rulers span it, and
 * tables and key-value blocks fill it with their indentation, so every part of a report ends at the same column.
 */
internal fun reportWidth(terminal: Terminal): Int =
    minOf(terminal.size.width, MAX_REPORT_WIDTH).coerceAtLeast(MIN_CONTENT_WIDTH + CONTENT_INDENT)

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
 * keep their full width, the others share the rest (see [fitColumnWidths]) and wrap, inside a word if needed. Nothing
 * is cut off or dropped, also not at the 80 columns of a pipe. [rowStyle] styles a cell on top of its column's style.
 */
internal fun fittedTable(
    columns: List<TableColumn>,
    cells: List<List<String>>,
    caption: String?,
    width: Int,
    rowStyle: (row: Int, column: Int, text: String) -> String = { _, _, text -> text },
): Widget {
    val natural = columns.mapIndexed { i, column -> maxOf(column.header.length, cells.maxOfOrNull { it[i].length } ?: 0) }
    val available = width - CELL_PADDING * columns.size
    val fitted = fitColumnWidths(
        natural,
        whole = columns.indices.filter { columns[it].whole }.toSet(),
        secondary = columns.indices.filter { columns[it].secondary }.toSet(),
        available = available,
    )
    val widths = fillWidth(fitted, available)
    return sectionTable {
        columns.forEachIndexed { i, column ->
            column(i) {
                // fixed, each with its own priority: Mordant splits the width of a priority among its columns by
                // float shares, which can move a character from one fixed column to another
                this.width = ColumnWidth(priority = columns.size - i, width = widths[i])
                if (column.whole) {
                    whitespace = Whitespace.NOWRAP
                } else {
                    whitespace = if (column.preserveSpaces) Whitespace.PRE_WRAP else Whitespace.NORMAL
                    overflowWrap = OverflowWrap.BREAK_WORD
                }
            }
        }
        header { rowFrom(columns.map { bold(it.header) }) }
        body {
            cells.forEachIndexed { r, row -> rowFrom(row.mapIndexed { i, text -> rowStyle(r, i, columns[i].style(text)) }) }
        }
        if (caption != null) captionBottom(yellow(caption))
    }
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

    /** Labels (gray, fixed width) and their values (wrapping), one pair per row; pairs with an empty value are left out. */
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
                body { for ((label, value) in shown) row(gray(label), value) }
            },
        )
    }

    /** The report so far. */
    fun text(): String = out.toString()
}
