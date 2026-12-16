package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.TextStyles.inverse
import com.github.ajalt.mordant.terminal.Terminal
import java.util.Locale
import kotlin.math.abs

/** The panes of the diff explorer. */
internal enum class DiffPane {
    SUMMARY,
    FILES,
}

/** How the diff explorer sorts the children of a directory. */
internal enum class DiffSort {
    NAME,
    DELTA,
}

/** How a line of the summary pane is colored. */
internal enum class SummaryKind {
    TEXT,
    HEADER,
    ADDED,
    REMOVED,
    MODIFIED,
    DIM,
}

/** A line of the summary pane: plain [text] (sanitized) and its [kind]. */
internal data class SummaryLine(val text: String, val kind: SummaryKind = SummaryKind.TEXT)

/** A visible row of the merged file tree. */
internal data class DiffTreeRow(val node: DiffNode, val treePrefix: String, val isExpanded: Boolean)

/** The state of the `kirc diff` explorer: selection, scroll positions, filters and expanded directories. */
internal class DiffTuiState(val diff: ImageDiff) {
    val summaryLines: List<SummaryLine> = summaryLines(diff.report)
    var focus: DiffPane = if (diff.fileTree != null) DiffPane.FILES else DiffPane.SUMMARY
    var summaryIndex: Int = 0
    var summaryScroll: Int = 0
    var fileIndex: Int = 0
    var fileScroll: Int = 0
    var showAdded: Boolean = true
    var showRemoved: Boolean = true
    var showModified: Boolean = true
    var showUnchanged: Boolean = false
    var sort: DiffSort = DiffSort.NAME
    var filterQuery: String = ""
    var filterActive: Boolean = false
    var showHelp: Boolean = false
    var splitPercent: Int? = null
    var lastWidth: Int = 120
    val expandedPaths: MutableSet<String> = hashSetOf("")

    private var revision = 0
    private var cachedRevision = -1
    private var cachedRows: List<DiffTreeRow> = emptyList()

    init {
        diff.fileTree?.let(::expandChangedDirs)
    }

    /** The rows of the file tree as filtered, sorted and expanded now. */
    fun visibleRows(): List<DiffTreeRow> {
        val root = diff.fileTree ?: return emptyList()
        if (cachedRevision == revision) return cachedRows
        cachedRows = flattenDiffTree(root, this)
        cachedRevision = revision
        if (fileIndex >= cachedRows.size) fileIndex = (cachedRows.size - 1).coerceAtLeast(0)
        return cachedRows
    }

    /** Whether [node] passes the change toggles. */
    fun showsChange(node: DiffNode): Boolean = when (node.change) {
        FileChange.ADDED -> showAdded
        FileChange.REMOVED -> showRemoved
        FileChange.MODIFIED -> showModified && node.changed.isNotEmpty()
        FileChange.UNCHANGED -> showUnchanged
    }

    /** Processes [key] with the page sizes of both panes; `false` when the user quits. */
    fun handleKey(key: DiveKey, filesPage: Int, summaryPage: Int): Boolean {
        if (showHelp) return handleHelpKey(key)
        if (filterActive) {
            handleFilterKey(key)
            return key != DiveKey.CtrlC
        }
        when (key) {
            DiveKey.CtrlC, DiveKey.Char('q'), DiveKey.Char('Q') -> return false

            DiveKey.Tab -> focus = if (focus == DiffPane.SUMMARY && diff.fileTree != null) DiffPane.FILES else DiffPane.SUMMARY

            DiveKey.Char('?') -> showHelp = true

            DiveKey.CtrlF, DiveKey.Char('/') -> if (diff.fileTree != null) {
                filterActive = true
                focus = DiffPane.FILES
            }

            DiveKey.Escape -> if (filterQuery.isNotEmpty()) changeView { filterQuery = "" }

            DiveKey.Char('a') -> changeView { showAdded = !showAdded }

            DiveKey.Char('r') -> changeView { showRemoved = !showRemoved }

            DiveKey.Char('m') -> changeView { showModified = !showModified }

            DiveKey.Char('u'), DiveKey.CtrlU -> changeView { showUnchanged = !showUnchanged }

            DiveKey.Char('s') -> changeView { sort = if (sort == DiffSort.NAME) DiffSort.DELTA else DiffSort.NAME }

            DiveKey.Char('e') -> diff.fileTree?.let { root -> changeView { expandAll(root) } }

            DiveKey.Char('c') -> changeView {
                expandedPaths.clear()
                expandedPaths.add("")
            }

            DiveKey.Char('[') -> adjustSplit(-SPLIT_STEP)

            DiveKey.Char(']') -> adjustSplit(SPLIT_STEP)

            else -> handleNavigation(key, filesPage, summaryPage)
        }
        return true
    }

    private fun handleNavigation(key: DiveKey, filesPage: Int, summaryPage: Int) {
        val page = if (focus == DiffPane.FILES) filesPage else summaryPage
        when (key) {
            DiveKey.Up, DiveKey.Char('k') -> move(-1, filesPage, summaryPage)

            DiveKey.Down, DiveKey.Char('j') -> move(1, filesPage, summaryPage)

            DiveKey.PageUp -> move(-page, filesPage, summaryPage)

            DiveKey.PageDown -> move(page, filesPage, summaryPage)

            DiveKey.Home -> move(Int.MIN_VALUE / 2, filesPage, summaryPage)

            DiveKey.End -> move(Int.MAX_VALUE / 2, filesPage, summaryPage)

            DiveKey.Enter, DiveKey.Space -> if (focus ==
                DiffPane.FILES
            ) {
                toggleSelected()
            } else if (diff.fileTree != null) {
                focus = DiffPane.FILES
            }

            DiveKey.Right, DiveKey.Char('l') -> if (focus == DiffPane.FILES) expandSelected()

            DiveKey.Left, DiveKey.Char('h') -> if (focus == DiffPane.FILES) collapseSelectedOrParent(filesPage)

            else -> Unit
        }
    }

    private fun handleHelpKey(key: DiveKey): Boolean {
        when (key) {
            DiveKey.CtrlC -> return false
            DiveKey.Char('?'), DiveKey.Escape, DiveKey.Enter, DiveKey.Space, DiveKey.Char('q'), DiveKey.Char('Q') -> showHelp = false
            else -> Unit
        }
        return true
    }

    private fun handleFilterKey(key: DiveKey) {
        when (key) {
            DiveKey.Enter -> filterActive = false

            DiveKey.Escape -> changeView {
                filterQuery = ""
                filterActive = false
            }

            DiveKey.Backspace -> if (filterQuery.isNotEmpty()) {
                changeView {
                    filterQuery = filterQuery.dropLast(if (filterQuery.length >= 2 && filterQuery.last().isLowSurrogate()) 2 else 1)
                }
            }

            DiveKey.Space -> changeView { filterQuery += ' ' }

            is DiveKey.Char -> if (!key.ch.isISOControl()) changeView { filterQuery += key.ch }

            is DiveKey.Text -> if (key.text.none { it.isISOControl() }) changeView { filterQuery += key.text }

            else -> Unit
        }
    }

    /** Applies [change] to the view settings and starts the file selection over. */
    private inline fun changeView(change: () -> Unit) {
        change()
        revision++
        fileIndex = 0
        fileScroll = 0
    }

    private fun move(delta: Int, filesPage: Int, summaryPage: Int) {
        if (focus == DiffPane.FILES) {
            val rows = visibleRows()
            if (rows.isEmpty()) return
            fileIndex = (fileIndex + delta).coerceIn(0, rows.size - 1)
            fileScroll = adjustScroll(fileIndex, fileScroll, filesPage)
        } else {
            if (summaryLines.isEmpty()) return
            summaryIndex = (summaryIndex + delta).coerceIn(0, summaryLines.size - 1)
            summaryScroll = adjustScroll(summaryIndex, summaryScroll, summaryPage)
        }
    }

    private fun adjustSplit(delta: Int) {
        val current = splitPercent ?: DEFAULT_SPLIT_PERCENT
        splitPercent = (current + delta).coerceIn(MIN_SPLIT_PERCENT, MAX_SPLIT_PERCENT)
    }

    private fun toggleSelected() {
        val node = visibleRows().getOrNull(fileIndex)?.node ?: return
        if (!node.isDir) return
        if (!expandedPaths.remove(node.path)) expandedPaths.add(node.path)
        revision++
    }

    private fun expandSelected() {
        val node = visibleRows().getOrNull(fileIndex)?.node ?: return
        if (node.isDir && expandedPaths.add(node.path)) revision++
    }

    private fun collapseSelectedOrParent(filesPage: Int) {
        val rows = visibleRows()
        val node = rows.getOrNull(fileIndex)?.node ?: return
        if (node.isDir && expandedPaths.remove(node.path)) {
            revision++
            return
        }
        val parent = node.path.substringBeforeLast('/', "")
        if (parent.isEmpty()) return
        val index = rows.indexOfFirst { it.node.path == parent }
        if (index >= 0) {
            fileIndex = index
            fileScroll = adjustScroll(fileIndex, fileScroll, filesPage)
        }
    }

    private fun expandAll(root: DiffNode) {
        val pending = ArrayDeque<DiffNode>()
        pending.addLast(root)
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            for (child in node.children.values) {
                if (child.isDir && child.children.isNotEmpty()) {
                    expandedPaths.add(child.path)
                    pending.addLast(child)
                }
            }
        }
    }

    /** Expands the directories holding changes (not the added or removed ones, which stand for their subtree), at most [MAX_AUTO_EXPANDED]. */
    private fun expandChangedDirs(root: DiffNode) {
        val pending = ArrayDeque<DiffNode>()
        pending.addLast(root)
        while (pending.isNotEmpty() && expandedPaths.size <= MAX_AUTO_EXPANDED) {
            val node = pending.removeFirst()
            for (child in node.children.values) {
                if (child.isDir && child.change == FileChange.MODIFIED && child.children.isNotEmpty()) {
                    expandedPaths.add(child.path)
                    pending.addLast(child)
                }
            }
        }
    }

    private companion object {
        const val MAX_AUTO_EXPANDED = 60
        const val SPLIT_STEP = 3
        const val DEFAULT_SPLIT_PERCENT = 42
        const val MIN_SPLIT_PERCENT = 25
        const val MAX_SPLIT_PERCENT = 65
    }
}

/** The visible rows of [root] for the filters, sort and expanded directories of [state]; a search expands every match. */
internal fun flattenDiffTree(root: DiffNode, state: DiffTuiState): List<DiffTreeRow> {
    val query = state.filterQuery.trim().lowercase(Locale.ROOT)
    val included = HashSet<String>()

    fun include(node: DiffNode): Boolean {
        var any = false
        for (child in node.children.values) {
            if (include(child)) any = true
        }
        val self = state.showsChange(node) && (query.isEmpty() || node.path.lowercase(Locale.ROOT).contains(query))
        val result = self || any
        if (result) included += node.path
        return result
    }
    include(root)

    val comparator = when (state.sort) {
        DiffSort.NAME -> compareBy<DiffNode> { !it.isDir }.thenBy { it.name.lowercase(Locale.ROOT) }
        DiffSort.DELTA -> compareByDescending<DiffNode> { abs(it.delta) }.thenBy { it.name.lowercase(Locale.ROOT) }
    }
    val rows = ArrayList<DiffTreeRow>()

    fun visit(parent: DiffNode, prefix: String) {
        val children = parent.children.values.filter { it.path in included }.sortedWith(comparator)
        for ((index, child) in children.withIndex()) {
            val last = index == children.lastIndex
            val expanded = child.isDir && child.children.isNotEmpty() && (query.isNotEmpty() || child.path in state.expandedPaths)
            rows += DiffTreeRow(child, prefix + if (last) "└─ " else "├─ ", expanded)
            if (expanded) visit(child, prefix + if (last) "   " else "│  ")
        }
    }
    visit(root, "")
    return rows
}

/** The summary pane's lines for [report]: both images, then a section per compared type. */
internal fun summaryLines(report: DiffReport): List<SummaryLine> = buildList {
    fun image(label: String, info: DiffImageInfo) = add(
        SummaryLine(
            "$label ${clean(info.name)}  ${clean(info.platform)}  ${info.digest.removePrefix("sha256:").take(SHORT_HEX)}  " +
                ProgressRenderer.formatBytes(info.compressedSizeBytes),
        ),
    )
    image("A", report.imageA)
    image("B", report.imageB)
    if (report.identical) add(SummaryLine("Identical: both are the same manifest", SummaryKind.MODIFIED))

    report.metadata?.let { changes ->
        add(SummaryLine("Metadata (${changes.size} ${plural(changes.size, "change")})", SummaryKind.HEADER))
        if (changes.isEmpty()) add(SummaryLine("  no differences", SummaryKind.DIM))
        for (change in changes) add(metadataLine(change))
    }
    report.layers?.let { layers ->
        add(SummaryLine("Layers (${layers.shared} shared, ${layers.onlyA} only in A, ${layers.onlyB} only in B)", SummaryKind.HEADER))
        add(SummaryLine("  compressed ${sizeChange(layers.sizeA, layers.sizeB)}"))
        for (row in layers.rows) add(layerLine(row))
    }
    report.history?.let { history ->
        add(
            SummaryLine(
                "History (+${history.added} −${history.removed} of ${history.stepsA} → ${history.stepsB} steps)",
                SummaryKind.HEADER,
            ),
        )
        for (step in history.steps) add(historyLine(step))
    }
    report.files?.let { files ->
        add(SummaryLine("Files", SummaryKind.HEADER))
        add(SummaryLine("  size ${sizeChange(files.sizeA, files.sizeB)}"))
        add(SummaryLine("  +${files.added} added (${ProgressRenderer.formatBytes(files.addedBytes)})", SummaryKind.ADDED))
        add(SummaryLine("  −${files.removed} removed (${ProgressRenderer.formatBytes(files.removedBytes)})", SummaryKind.REMOVED))
        add(SummaryLine("  ~${files.modified} modified", SummaryKind.MODIFIED))
        if (files.mtimeOnly > 0) add(SummaryLine("  ${files.mtimeOnly} with a new mtime only", SummaryKind.DIM))
    }
}

private fun metadataLine(change: MetadataChange): SummaryLine {
    val a = change.a?.let(::clean)
    val b = change.b?.let(::clean)
    return when {
        a == null -> SummaryLine("+ ${change.field}: $b", SummaryKind.ADDED)
        b == null -> SummaryLine("- ${change.field}: $a", SummaryKind.REMOVED)
        else -> SummaryLine("~ ${change.field}: $a → $b", SummaryKind.MODIFIED)
    }
}

private fun layerLine(row: LayerDiffRow): SummaryLine {
    val (marker, kind) = when (row.presence) {
        LayerPresence.SHARED -> "=" to SummaryKind.TEXT
        LayerPresence.ONLY_A -> "-" to SummaryKind.REMOVED
        LayerPresence.ONLY_B -> "+" to SummaryKind.ADDED
    }
    val positions = "${row.indexA?.let { "A#$it" }.orEmpty().padEnd(5)}${row.indexB?.let { "B#$it" }.orEmpty().padEnd(5)}"
    return SummaryLine("$marker $positions${ProgressRenderer.formatBytes(row.sizeBytes).padStart(10)}  ${clean(row.command)}", kind)
}

private fun historyLine(step: HistoryLine): SummaryLine {
    val (marker, kind) = when (step.change) {
        FileChange.ADDED -> "+" to SummaryKind.ADDED
        FileChange.REMOVED -> "-" to SummaryKind.REMOVED
        else -> " " to SummaryKind.DIM
    }
    return SummaryLine("$marker ${clean(step.command)}", kind)
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)

private fun plural(count: Int, word: String): String = if (count == 1) word else "${word}s"

/** `A → B (±delta)` in readable sizes. */
internal fun sizeChange(a: Long, b: Long): String =
    "${ProgressRenderer.formatBytes(a)} → ${ProgressRenderer.formatBytes(b)} (${signedBytes(b - a)})"

/** [delta] as a readable size with its sign; `±0 B` for none. */
internal fun signedBytes(delta: Long): String = when {
    delta > 0 -> "+${ProgressRenderer.formatBytes(delta)}"
    delta < 0 -> "-${ProgressRenderer.formatBytes(-delta)}"
    else -> "±0 B"
}

private const val SHORT_HEX = 12

/** The size and placement of the panes of a frame. */
internal data class DiffLayout(
    val stacked: Boolean,
    val leftWidth: Int,
    val rightWidth: Int,
    val summaryHeight: Int,
    val filesHeight: Int,
) {
    /** Rows of summary lines shown (title and detail footer excluded). */
    val summaryPage: Int get() = (summaryHeight - 1 - summaryFooter(summaryHeight)).coerceAtLeast(1)

    /** Rows of files shown (title, header and detail footer excluded). */
    val filesPage: Int get() = (filesHeight - 2 - filesFooter(filesHeight)).coerceAtLeast(1)
}

private fun summaryFooter(height: Int): Int = if (height >= 10) 3 else 0

private fun filesFooter(height: Int): Int = if (height >= 8) 2 else 0

/** The layout of a frame of [width] x [height] (at least 50 x 16): side by side from [STACKED_LAYOUT_THRESHOLD] columns, else stacked. */
internal fun diffLayout(state: DiffTuiState, width: Int, height: Int): DiffLayout {
    val w = width.coerceAtLeast(MIN_WIDTH)
    val bodyHeight = height.coerceAtLeast(MIN_HEIGHT) - 1
    if (w < STACKED_LAYOUT_THRESHOLD) {
        val summaryHeight = (bodyHeight * STACKED_SUMMARY_SHARE).toInt().coerceAtLeast(MIN_PANE_HEIGHT)
        return DiffLayout(true, w, w, summaryHeight, (bodyHeight - summaryHeight).coerceAtLeast(MIN_PANE_HEIGHT))
    }
    val natural = (state.summaryLines.maxOfOrNull { it.text.length } ?: 0) + 2
    val auto = natural.coerceIn(MIN_LEFT_WIDTH, w * DEFAULT_LEFT_PERCENT / 100)
    val left = (state.splitPercent?.let { w * it / 100 } ?: auto).coerceIn(MIN_LEFT_WIDTH, w - MIN_RIGHT_WIDTH)
    return DiffLayout(false, left, w - left - 1, bodyHeight, bodyHeight)
}

private const val MIN_WIDTH = 50
private const val MIN_HEIGHT = 16
private const val MIN_PANE_HEIGHT = 6
private const val MIN_LEFT_WIDTH = 30
private const val MIN_RIGHT_WIDTH = 40
private const val DEFAULT_LEFT_PERCENT = 45
private const val STACKED_SUMMARY_SHARE = 0.4

/** The diff explorer of [state] as a [TuiView]. */
internal class DiffView(val state: DiffTuiState) : TuiView {
    override fun render(width: Int, height: Int, terminal: Terminal): String = renderDiffFrame(state, width, height, terminal)

    override fun handleKey(key: DiveKey, width: Int, height: Int): Boolean {
        val layout = diffLayout(state, width, height)
        return state.handleKey(key, layout.filesPage, layout.summaryPage)
    }
}

/** The full frame of the diff explorer for a terminal of [width] x [height]. */
internal fun renderDiffFrame(
    state: DiffTuiState,
    width: Int,
    height: Int,
    terminal: Terminal = Terminal(ansiLevel = AnsiLevel.TRUECOLOR),
): String {
    val w = width.coerceAtLeast(MIN_WIDTH)
    val h = height.coerceAtLeast(MIN_HEIGHT)
    state.lastWidth = w
    val layout = diffLayout(state, w, h)
    val bodyHeight = h - 1
    val sb = StringBuilder(w * h * 2)
    sb.append("\u001B[H")
    if (layout.stacked) {
        val lines = renderSummaryPane(state, w, layout.summaryHeight, layout, terminal) +
            renderDiffFilesPane(state, w, layout.filesHeight, layout, terminal)
        for (row in 0 until bodyHeight) {
            sb.append("\u001B[${row + 1};1H").append(lines.getOrElse(row) { " ".repeat(w) }).append("\u001B[K")
        }
    } else {
        val left = renderSummaryPane(state, layout.leftWidth, bodyHeight, layout, terminal)
        val right = renderDiffFilesPane(state, layout.rightWidth, bodyHeight, layout, terminal)
        val separator = style(gray, "│", terminal)
        for (row in 0 until bodyHeight) {
            sb.append("\u001B[${row + 1};1H").append(left.getOrElse(row) { " ".repeat(layout.leftWidth) })
            sb.append("\u001B[${row + 1};${layout.leftWidth + 1}H").append(separator)
                .append(right.getOrElse(row) { " ".repeat(layout.rightWidth) }).append("\u001B[K")
        }
    }
    sb.append("\u001B[$h;1H").append(renderDiffFooter(state, w, terminal)).append("\u001B[K")
    if (state.showHelp) sb.append(renderKeyPopup(DIFF_KEYS, w, h, terminal))
    return sb.toString()
}

private fun renderSummaryPane(state: DiffTuiState, width: Int, height: Int, layout: DiffLayout, terminal: Terminal): List<String> {
    val lines = ArrayList<String>(height)
    val active = state.focus == DiffPane.SUMMARY
    lines += paneTitle("Summary", active, width, terminal)
    val page = layout.summaryPage.coerceAtMost((height - 1).coerceAtLeast(0))
    state.summaryScroll = adjustScroll(state.summaryIndex, state.summaryScroll, page, state.summaryLines.size)
    for (i in 0 until page) {
        val index = state.summaryScroll + i
        val line = state.summaryLines.getOrNull(index)
        lines += when {
            line == null -> " ".repeat(width)
            active && index == state.summaryIndex -> style(terminal, padTruncate(" ${line.text}", width)) { inverse(it) }
            else -> styledSummary(line, width, terminal)
        }
    }
    val footer = summaryFooter(height).coerceAtMost(height - 1 - page)
    if (footer > 0) {
        lines += style(gray, "─".repeat(width), terminal)
        val selected = state.summaryLines.getOrNull(state.summaryIndex)?.text?.trim().orEmpty()
        val wrapped = wrapText(selected, width)
        for (i in 0 until footer - 1) lines += padTruncate(wrapped.getOrElse(i) { "" }, width)
    }
    return lines
}

private fun styledSummary(line: SummaryLine, width: Int, terminal: Terminal): String {
    val text = padTruncate(" ${line.text}", width)
    return when (line.kind) {
        SummaryKind.TEXT -> text
        SummaryKind.HEADER -> style(cyan + bold, text, terminal)
        SummaryKind.ADDED -> style(green, text, terminal)
        SummaryKind.REMOVED -> style(red, text, terminal)
        SummaryKind.MODIFIED -> style(yellow, text, terminal)
        SummaryKind.DIM -> style(gray, text, terminal)
    }
}

private fun renderDiffFilesPane(state: DiffTuiState, width: Int, height: Int, layout: DiffLayout, terminal: Terminal): List<String> {
    val lines = ArrayList<String>(height)
    val active = state.focus == DiffPane.FILES
    val toggles = buildString {
        append(if (state.showAdded) "+" else "·")
        append(if (state.showRemoved) "-" else "·")
        append(if (state.showModified) "~" else "·")
        append(if (state.showUnchanged) "=" else "·")
    }
    val sortLabel = if (state.sort == DiffSort.NAME) "Name" else "Δ Size"
    val filterBadge = if (state.filterQuery.isNotEmpty()) " | /${state.filterQuery}" else ""
    lines += paneTitle("Files A → B [$toggles | $sortLabel$filterBadge]", active, width, terminal)
    val root = state.diff.fileTree
    if (root == null) {
        val message = if (state.diff.report.identical) {
            "The images are identical: no layer was read."
        } else {
            "Files were not compared (add --type files)."
        }
        lines += style(gray, padTruncate(" $message", width), terminal)
        while (lines.size < height) lines += " ".repeat(width)
        return lines
    }
    val showMode = width >= MODE_COLUMN_WIDTH
    lines +=
        style(terminal, padTruncate("  ${if (showMode) "Permission " else ""}${"Size".padStart(9)} ${"Δ".padStart(10)}  Filetree", width)) {
            bold(it)
        }
    val rows = state.visibleRows()
    val page = layout.filesPage.coerceAtMost((height - 2).coerceAtLeast(0))
    state.fileScroll = adjustScroll(state.fileIndex, state.fileScroll, page, rows.size)
    for (i in 0 until page) {
        val index = state.fileScroll + i
        val row = rows.getOrNull(index)
        lines += if (row == null) {
            if (i == 0 &&
                rows.isEmpty()
            ) {
                style(gray, padTruncate(" no paths match the filters (a/r/m/u toggle them)", width), terminal)
            } else {
                " ".repeat(width)
            }
        } else {
            diffFileRow(row, width, showMode, active && index == state.fileIndex, terminal)
        }
    }
    if (filesFooter(height) > 0 && lines.size + 2 <= height) {
        lines += style(gray, "─".repeat(width), terminal)
        lines += padTruncate(rows.getOrNull(state.fileIndex)?.node?.let(::nodeDetail).orEmpty(), width)
    }
    while (lines.size < height) lines += " ".repeat(width)
    return lines
}

private const val MODE_COLUMN_WIDTH = 72
private const val UNIX_MODE_WIDTH = 10

private fun diffFileRow(row: DiffTreeRow, width: Int, showMode: Boolean, selected: Boolean, terminal: Terminal): String {
    val node = row.node
    val entry = node.entry
    val marker = changeMarker(node)
    val size = ProgressRenderer.formatBytes(if (node.inB) node.sizeB else node.sizeA).padStart(9)
    val delta = (if (node.delta == 0L) "" else signedBytes(node.delta)).padStart(10)
    val mode = if (showMode) (entry?.let { formatUnixMode(it.mode, it.isDir, it.isSymlink) } ?: " ".repeat(UNIX_MODE_WIDTH)) + " " else ""
    val meta = "$marker $mode$size $delta  "
    val glyph = when {
        !node.isDir || node.children.isEmpty() -> ""
        row.isExpanded -> "▾ "
        else -> "▸ "
    }
    val link = entry?.linkName?.takeIf { entry.isSymlink }?.let { " -> ${sanitizeForTerminal(it)}" }.orEmpty()
    val wholeSubtree = node.change == FileChange.ADDED || node.change == FileChange.REMOVED
    val rolled = if (wholeSubtree && node.isDir && node.count > 1) {
        " (${node.count - 1} entries)"
    } else {
        ""
    }
    val name =
        truncatePlain("$glyph${sanitizeForTerminal(node.name)}$link$rolled", (width - meta.length - row.treePrefix.length).coerceAtLeast(1))
    if (selected) return style(terminal, padTruncate("$meta${row.treePrefix}$name", width)) { inverse(it) }
    val color: TextStyle? = changeColor(node)
    val styledName = color?.let { style(it, name, terminal) } ?: name
    val styledMarker = color?.let { style(it, marker, terminal) } ?: marker
    val pad = (width - meta.length - row.treePrefix.length - name.length).coerceAtLeast(0)
    return "$styledMarker${style(gray, meta.drop(1), terminal)}${style(gray, row.treePrefix, terminal)}$styledName${" ".repeat(pad)}"
}

private fun changeMarker(node: DiffNode): String = when (node.change) {
    FileChange.ADDED -> "+"
    FileChange.REMOVED -> "-"
    FileChange.MODIFIED -> "~"
    FileChange.UNCHANGED -> " "
}

private fun changeColor(node: DiffNode): TextStyle? = when (node.change) {
    FileChange.ADDED -> green
    FileChange.REMOVED -> red
    FileChange.MODIFIED -> yellow
    FileChange.UNCHANGED -> if (node.isDir) cyan else null
}

/** One line on the selected path: its change and, for a modified one, A's and B's values of what differs. */
internal fun nodeDetail(node: DiffNode): String {
    val path = sanitizeForTerminal(displayPath(node))
    val type = entryType(node.entry)
    return when (node.change) {
        FileChange.ADDED -> "+ $path added: $type, ${ProgressRenderer.formatBytes(node.sizeB)}${entriesText(node)}${attributes(node.b)}"

        FileChange.REMOVED -> "- $path removed: $type, ${ProgressRenderer.formatBytes(node.sizeA)}${entriesText(node)}${attributes(node.a)}"

        FileChange.MODIFIED -> {
            val a = node.a
            val b = node.b
            val parts = if (a != null && b != null && node.changed.isNotEmpty()) {
                node.changed.map { attribute ->
                    "$attribute ${attributeValue(attribute, a, node.sizeA)} → ${attributeValue(attribute, b, node.sizeB)}"
                }
            } else {
                listOf("contents changed, ${sizeChange(node.sizeA, node.sizeB)}")
            }
            "~ $path ${parts.joinToString(", ")}"
        }

        FileChange.UNCHANGED -> {
            val mtime = if (node.mtimeOnly) " (new mtime only)" else ""
            "  $path unchanged: $type, ${ProgressRenderer.formatBytes(node.sizeB)}$mtime"
        }
    }
}

private fun entriesText(node: DiffNode): String = if (node.isDir && node.count > 1) ", ${node.count - 1} entries" else ""

private fun attributes(entry: TarFileEntry?): String =
    entry?.let { ", ${formatUnixMode(it.mode, it.isDir, it.isSymlink)} ${it.uid}:${it.gid}" }.orEmpty()

private fun attributeValue(attribute: String, entry: TarFileEntry, size: Long): String = when (attribute) {
    "type" -> entryType(entry)
    "size" -> ProgressRenderer.formatBytes(size)
    "mode" -> formatUnixMode(entry.mode, entry.isDir, entry.isSymlink)
    "owner" -> "${entry.uid}:${entry.gid}"
    else -> entry.linkName?.let(::sanitizeForTerminal) ?: "(none)"
}

private fun renderDiffFooter(state: DiffTuiState, width: Int, terminal: Terminal): String {
    val safeWidth = (width - 1).coerceAtLeast(1)
    if (state.showHelp) return style(cyan, padTruncate(" Press ?, Esc, Enter, or q to close help", safeWidth), terminal)
    if (state.filterActive) {
        return style(cyan, padTruncate(" Search: ${state.filterQuery}_   (Enter: apply | Esc: clear)", safeWidth), terminal)
    }
    val rows = state.visibleRows().size
    val items = mutableListOf(
        " File ${if (rows > 0) state.fileIndex + 1 else 0}/$rows",
        "Tab: Pane",
        "/: Search",
        "a/r/m/u: Added/Removed/Modified/Unchanged",
        "s: Sort",
        "e/c: Expand/Collapse",
        "?: Keys",
        "q: Quit",
    )
    while (items.size > 2 && items.joinToString(" │ ").length > safeWidth) items.removeAt(items.size - 3)
    return style(gray, padTruncate(items.joinToString(" │ "), safeWidth), terminal)
}

private val DIFF_KEYS = listOf(
    "Tab" to "Switch pane (Summary / Files)",
    "↑ / ↓ or j / k" to "Move selection up / down",
    "PgUp / PgDn" to "Scroll page up / down",
    "Home / End" to "Jump to top / bottom",
    "Enter / Space" to "Expand or collapse directory",
    "→ / l  |  ← / h" to "Expand dir  |  Collapse or parent",
    "e / c" to "Expand all  |  Collapse all",
    "a / r / m" to "Toggle added / removed / modified",
    "u" to "Toggle unchanged paths",
    "s" to "Sort by name / size change",
    "/  |  Esc" to "Search paths  |  Clear search",
    "[ / ]" to "Move split divider left / right",
    "?  |  q / Ctrl+C" to "Toggle help  |  Quit",
)
