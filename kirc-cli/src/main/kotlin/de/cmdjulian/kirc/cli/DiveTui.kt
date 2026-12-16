package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.input.KeyboardEvent
import com.github.ajalt.mordant.input.RawModeScope
import com.github.ajalt.mordant.input.enterRawModeOrNull
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.magenta
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.TextStyles.inverse
import com.github.ajalt.mordant.terminal.Terminal
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.PrintStream
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.milliseconds

internal enum class FocusPane {
    LAYERS,
    IMAGE_DETAILS,
    FILES,
}

internal enum class TreeViewMode {
    AGGREGATED,
    LAYER_CHANGES,
}

internal enum class SortMode {
    NAME,
    SIZE_DESC,
}

internal sealed interface DiveKey {
    data object Up : DiveKey
    data object Down : DiveKey
    data object Left : DiveKey
    data object Right : DiveKey
    data object PageUp : DiveKey
    data object PageDown : DiveKey
    data object Home : DiveKey
    data object End : DiveKey
    data object Tab : DiveKey
    data object Enter : DiveKey
    data object Space : DiveKey
    data object Backspace : DiveKey
    data object Escape : DiveKey
    data object CtrlC : DiveKey
    data object CtrlA : DiveKey
    data object CtrlU : DiveKey
    data object CtrlF : DiveKey
    data class Char(val ch: kotlin.Char) : DiveKey

    /** A printable code point outside the BMP (encoded as a surrogate pair), e.g. an emoji. */
    data class Text(val text: String) : DiveKey
}

/**
 * A screen of the interactive explorer (`dive`, `diff`): it draws whole frames and handles keys, while [DiveTui] owns
 * the terminal, the raw mode and the key loop.
 */
internal interface TuiView {
    /** The frame for a terminal of [width] x [height], cursor positioning included. */
    fun render(width: Int, height: Int, terminal: Terminal): String

    /** Handles [key] on a terminal of [width] x [height]; `false` quits. */
    fun handleKey(key: DiveKey, width: Int, height: Int): Boolean
}

/** The dive explorer of [state] as a [TuiView]. */
internal class DiveView(val state: DiveState) : TuiView {
    override fun render(width: Int, height: Int, terminal: Terminal): String {
        val (layersPageSize, filesPageSize) = computePageSizes(width, height, state.analysis.layers.size)
        state.layerScroll = adjustScroll(state.selectedLayerIndex, state.layerScroll, layersPageSize, state.analysis.layers.size)
        state.fileScroll = adjustScroll(state.selectedFileIndex, state.fileScroll, filesPageSize, state.visibleRows().size)
        return renderFrame(state, width, height, terminal)
    }

    override fun handleKey(key: DiveKey, width: Int, height: Int): Boolean {
        val (layersPageSize, filesPageSize) = computePageSizes(width, height, state.analysis.layers.size)
        return state.handleKey(key, filesPageSize, layersPageSize)
    }
}

internal data class VisibleTreeRow(val node: TreeNode, val treePrefix: String, val isExpanded: Boolean)

internal class DiveState(val analysis: DiveAnalysis) {
    var focus: FocusPane = FocusPane.LAYERS
    var selectedLayerIndex: Int = (analysis.layers.size - 1).coerceAtLeast(0)
    var layerScroll: Int = 0
    var imageDetailsScroll: Int = 0
    var lastImageDetailsTotalLines: Int = 0
    var lastImageDetailsPageSize: Int = 10
    var selectedFileIndex: Int = 0
    var fileScroll: Int = 0
    var viewMode: TreeViewMode = TreeViewMode.AGGREGATED
    var showUnmodified: Boolean = true
    var sortMode: SortMode = SortMode.NAME
    var filterQuery: String = ""
    var filterActive: Boolean = false
    var splitPercent: Int? = null
    var lastRenderWidth: Int = 120
    var lastLeftWidth: Int = 54
    var showStackedDetails: Boolean = false
    var preDetailsFocus: FocusPane = FocusPane.LAYERS
    var showHelpPopup: Boolean = false
    val expandedPaths: MutableSet<String> = hashSetOf("")

    init {
        autoExpandCurrentLayer()
    }

    private var cachedKey: Any? = null
    private var cachedRows: List<VisibleTreeRow> = emptyList()

    val currentLayer: AnalyzedLayer?
        get() = analysis.layers.getOrNull(selectedLayerIndex)

    fun visibleRows(): List<VisibleTreeRow> {
        val layer = currentLayer ?: return emptyList()
        val key = listOf(layer.index, viewMode, showUnmodified, sortMode, filterQuery, expandedPaths.toSet())
        if (key == cachedKey) return cachedRows
        val rows = flattenVisibleTree(
            root = layer.tree,
            expandedPaths = expandedPaths,
            viewMode = viewMode,
            showUnmodified = showUnmodified,
            sortMode = sortMode,
            filterQuery = filterQuery,
        )
        cachedKey = key
        cachedRows = rows
        if (selectedFileIndex >= rows.size) {
            selectedFileIndex = (rows.size - 1).coerceAtLeast(0)
        }
        return rows
    }

    /** Processes [key] and returns `false` if the user requested to quit. */
    fun handleKey(key: DiveKey, filePageSize: Int = 20, layerPageSize: Int = 10): Boolean {
        if (showHelpPopup) return handleHelpPopupKey(key)
        if (filterActive) return handleFilterKey(key)

        when (key) {
            DiveKey.CtrlC, DiveKey.Char('q'), DiveKey.Char('Q') -> return false

            DiveKey.Tab -> cycleFocus()

            DiveKey.CtrlA, DiveKey.Char('a'), DiveKey.Char('A') -> toggleViewMode()

            DiveKey.CtrlU, DiveKey.Char('u'), DiveKey.Char('U') -> {
                showUnmodified = !showUnmodified
                resetFileSelection()
            }

            DiveKey.Char('s'), DiveKey.Char('S') -> {
                sortMode = if (sortMode == SortMode.NAME) SortMode.SIZE_DESC else SortMode.NAME
                resetFileSelection()
            }

            DiveKey.Char('[') -> adjustSplit(-3)

            DiveKey.Char(']') -> adjustSplit(3)

            DiveKey.Char('e'), DiveKey.Char('E') -> expandAllDirs()

            DiveKey.Char('c'), DiveKey.Char('C') -> collapseAllDirs()

            DiveKey.Char('d'), DiveKey.Char('D') -> toggleDetailsPane()

            DiveKey.Char('?') -> showHelpPopup = true

            DiveKey.CtrlF, DiveKey.Char('/') -> {
                filterActive = true
                focus = FocusPane.FILES
            }

            DiveKey.Escape -> if (filterQuery.isNotEmpty()) {
                filterQuery = ""
                resetFileSelection()
            }

            else -> handleNavigationKey(key, filePageSize, layerPageSize)
        }
        return true
    }

    private fun handleNavigationKey(key: DiveKey, filePageSize: Int, layerPageSize: Int) {
        when (key) {
            DiveKey.Up, DiveKey.Char('k') -> moveSelection(-1, filePageSize, layerPageSize)

            DiveKey.Down, DiveKey.Char('j') -> moveSelection(1, filePageSize, layerPageSize)

            DiveKey.PageUp -> moveSelection(-pageSizeForFocus(filePageSize, layerPageSize), filePageSize, layerPageSize)

            DiveKey.PageDown -> moveSelection(pageSizeForFocus(filePageSize, layerPageSize), filePageSize, layerPageSize)

            DiveKey.Home -> moveSelection(Int.MIN_VALUE / 2, filePageSize, layerPageSize)

            DiveKey.End -> moveSelection(Int.MAX_VALUE / 2, filePageSize, layerPageSize)

            DiveKey.Enter, DiveKey.Space -> {
                if (focus == FocusPane.FILES) toggleSelectedDir() else focus = FocusPane.FILES
            }

            DiveKey.Right, DiveKey.Char('l') -> if (focus == FocusPane.FILES) expandSelectedDir()

            DiveKey.Left, DiveKey.Char('h') -> if (focus == FocusPane.FILES) collapseSelectedOrParent(filePageSize)

            else -> Unit
        }
    }

    private fun handleHelpPopupKey(key: DiveKey): Boolean {
        when (key) {
            DiveKey.CtrlC -> return false

            DiveKey.Char('?'), DiveKey.Escape, DiveKey.Enter, DiveKey.Space, DiveKey.Char('q'), DiveKey.Char('Q') ->
                showHelpPopup = false

            else -> Unit
        }
        return true
    }

    private fun handleFilterKey(key: DiveKey): Boolean {
        when (key) {
            DiveKey.CtrlC -> return false

            DiveKey.Enter -> filterActive = false

            DiveKey.Escape -> {
                filterQuery = ""
                filterActive = false
                resetFileSelection()
            }

            DiveKey.Backspace -> if (filterQuery.isNotEmpty()) {
                filterQuery = filterQuery.dropLast(if (filterQuery.length >= 2 && filterQuery.last().isLowSurrogate()) 2 else 1)
                resetFileSelection()
            }

            DiveKey.Space -> {
                filterQuery += ' '
                resetFileSelection()
            }

            is DiveKey.Char -> if (!key.ch.isISOControl()) {
                filterQuery += key.ch
                resetFileSelection()
            }

            is DiveKey.Text -> if (key.text.none { it.isISOControl() }) {
                filterQuery += key.text
                resetFileSelection()
            }

            else -> Unit
        }
        return true
    }

    private fun resetFileSelection() {
        selectedFileIndex = 0
        fileScroll = 0
    }

    private fun cycleFocus() {
        val stacked = lastRenderWidth < STACKED_LAYOUT_THRESHOLD
        focus = if (stacked) {
            when {
                showStackedDetails || focus == FocusPane.IMAGE_DETAILS -> focus
                focus == FocusPane.LAYERS -> FocusPane.FILES
                else -> FocusPane.LAYERS
            }
        } else {
            when (focus) {
                FocusPane.LAYERS -> FocusPane.FILES
                FocusPane.FILES -> FocusPane.IMAGE_DETAILS
                FocusPane.IMAGE_DETAILS -> FocusPane.LAYERS
            }
        }
    }

    private fun toggleViewMode() {
        viewMode = if (viewMode == TreeViewMode.AGGREGATED) {
            TreeViewMode.LAYER_CHANGES
        } else {
            TreeViewMode.AGGREGATED
        }
        resetFileSelection()
    }

    private fun toggleDetailsPane() {
        if (showStackedDetails || focus == FocusPane.IMAGE_DETAILS) {
            showStackedDetails = false
            if (focus == FocusPane.IMAGE_DETAILS) {
                focus = preDetailsFocus
            }
        } else {
            preDetailsFocus = focus
            showStackedDetails = true
            focus = FocusPane.IMAGE_DETAILS
        }
    }

    private fun pageSizeForFocus(filePageSize: Int, layerPageSize: Int): Int = when (focus) {
        FocusPane.FILES -> filePageSize
        FocusPane.IMAGE_DETAILS -> lastImageDetailsPageSize
        FocusPane.LAYERS -> layerPageSize
    }

    private fun moveSelection(delta: Int, filePageSize: Int, layerPageSize: Int) {
        when (focus) {
            FocusPane.LAYERS -> {
                val count = analysis.layers.size
                if (count == 0) return
                val next = (selectedLayerIndex + delta).coerceIn(0, count - 1)
                if (next != selectedLayerIndex) {
                    selectedLayerIndex = next
                    autoExpandCurrentLayer()
                }
                layerScroll = adjustScroll(selectedLayerIndex, layerScroll, layerPageSize)
                selectedFileIndex = 0
                fileScroll = 0
            }

            FocusPane.IMAGE_DETAILS -> {
                val maxScroll = (lastImageDetailsTotalLines - lastImageDetailsPageSize).coerceAtLeast(0)
                imageDetailsScroll = (imageDetailsScroll + delta).coerceIn(0, maxScroll)
            }

            FocusPane.FILES -> {
                val rows = visibleRows()
                if (rows.isEmpty()) return
                selectedFileIndex = (selectedFileIndex + delta).coerceIn(0, rows.size - 1)
                fileScroll = adjustScroll(selectedFileIndex, fileScroll, filePageSize)
            }
        }
    }

    private fun adjustSplit(deltaPct: Int) {
        val w = lastRenderWidth.coerceAtLeast(STACKED_LAYOUT_THRESHOLD)
        val maxLeftWidth = maxLeftPaneWidth(w)
        val minPct = ((30 * 100 + w - 1) / w).coerceIn(20, 55)
        val maxPct = (maxLeftWidth * 100 / w).coerceIn(minPct, 55)
        val currentPct = splitPercent ?: (lastLeftWidth * 100 / w).coerceIn(minPct, maxPct)
        splitPercent = (currentPct + deltaPct).coerceIn(minPct, maxPct)
    }

    private fun expandAllDirs() {
        val layer = currentLayer ?: return
        expandedPaths.clear()
        expandedPaths.add("")
        fun collect(node: TreeNode) {
            for (child in node.children.values) {
                if (child.isDir) {
                    expandedPaths.add(child.path)
                    collect(child)
                }
            }
        }
        collect(layer.tree)
    }

    private fun collapseAllDirs() {
        expandedPaths.clear()
        expandedPaths.add("")
        selectedFileIndex = 0
        fileScroll = 0
    }

    private fun autoExpandCurrentLayer() {
        expandedPaths.clear()
        expandedPaths.add("")
        val layer = currentLayer ?: return
        val changedDirs = LinkedHashSet<String>()
        fun collect(node: TreeNode) {
            for (child in node.children.values) {
                if (child.isDir) {
                    val hasDirectChange = child.children.values.any { it.change != ChangeType.UNCHANGED }
                    if (hasDirectChange || child.change != ChangeType.UNCHANGED) {
                        var p = child.path
                        while (p.isNotEmpty()) {
                            changedDirs.add(p)
                            p = p.substringBeforeLast('/', "")
                        }
                    }
                    collect(child)
                }
            }
        }
        collect(layer.tree)
        if (changedDirs.isNotEmpty()) {
            expandedPaths.addAll(changedDirs.take(60))
        } else {
            // Fallback: expand top-level directories that have few children
            for (child in layer.tree.children.values) {
                if (child.isDir && child.children.size in 1..25) {
                    expandedPaths.add(child.path)
                }
            }
        }
    }

    private fun toggleSelectedDir() {
        val row = visibleRows().getOrNull(selectedFileIndex) ?: return
        if (!row.node.isDir) return
        if (row.node.path in expandedPaths) {
            expandedPaths.remove(row.node.path)
        } else {
            expandedPaths.add(row.node.path)
        }
    }

    private fun expandSelectedDir() {
        val row = visibleRows().getOrNull(selectedFileIndex) ?: return
        if (row.node.isDir) {
            expandedPaths.add(row.node.path)
        }
    }

    private fun collapseSelectedOrParent(filePageSize: Int) {
        val rows = visibleRows()
        val row = rows.getOrNull(selectedFileIndex) ?: return
        if (row.node.isDir && row.node.path in expandedPaths) {
            expandedPaths.remove(row.node.path)
            return
        }
        val parentPath = row.node.path.substringBeforeLast('/', "")
        if (parentPath.isEmpty()) return
        val parentIdx = rows.indexOfFirst { it.node.path == parentPath }
        if (parentIdx >= 0) {
            selectedFileIndex = parentIdx
            fileScroll = adjustScroll(selectedFileIndex, fileScroll, filePageSize)
        }
    }
}

internal fun adjustScroll(selected: Int, currentScroll: Int, pageSize: Int, totalItems: Int = Int.MAX_VALUE): Int {
    val size = pageSize.coerceAtLeast(1)
    val maxScroll = (totalItems - size).coerceAtLeast(0)
    val clamped = currentScroll.coerceIn(0, maxScroll)
    return when {
        selected < clamped -> selected
        selected >= clamped + size -> selected - size + 1
        else -> clamped
    }
}

@Suppress("LongParameterList") // the tree and the view settings of the TUI
internal fun flattenVisibleTree(
    root: TreeNode,
    expandedPaths: Set<String>,
    viewMode: TreeViewMode,
    showUnmodified: Boolean,
    sortMode: SortMode,
    filterQuery: String,
): List<VisibleTreeRow> {
    val query = filterQuery.trim().lowercase(Locale.ROOT)
    val matchingPaths = if (query.isNotEmpty() || viewMode == TreeViewMode.LAYER_CHANGES || !showUnmodified) {
        collectIncludedPaths(root, viewMode, showUnmodified, query)
    } else {
        null
    }

    val result = ArrayList<VisibleTreeRow>()

    fun sortNodes(nodes: Collection<TreeNode>): List<TreeNode> = when (sortMode) {
        SortMode.NAME -> nodes.sortedWith(compareBy<TreeNode> { !it.isDir }.thenBy { it.name.lowercase(Locale.ROOT) })
        SortMode.SIZE_DESC -> nodes.sortedWith(compareByDescending<TreeNode> { it.size }.thenBy { it.name.lowercase(Locale.ROOT) })
    }

    fun visitChildren(parent: TreeNode, prefix: String) {
        val children = sortNodes(parent.children.values).filter { child ->
            matchingPaths == null || child.path in matchingPaths
        }
        for ((idx, child) in children.withIndex()) {
            val isLast = idx == children.lastIndex
            val branch = if (isLast) "└─ " else "├─ "
            val forceExpand = query.isNotEmpty()
            val isExpanded = child.isDir && (forceExpand || child.path in expandedPaths)
            result += VisibleTreeRow(
                node = child,
                treePrefix = "$prefix$branch",
                isExpanded = isExpanded,
            )
            if (isExpanded) {
                val childPrefix = prefix + if (isLast) "   " else "│  "
                visitChildren(child, childPrefix)
            }
        }
    }

    visitChildren(root, "")
    return result
}

private fun collectIncludedPaths(root: TreeNode, viewMode: TreeViewMode, showUnmodified: Boolean, query: String): Set<String> {
    val included = HashSet<String>()

    fun dfs(node: TreeNode): Boolean {
        val selfMatchesMode = when {
            viewMode == TreeViewMode.LAYER_CHANGES && node.change == ChangeType.UNCHANGED -> false
            !showUnmodified && node.change == ChangeType.UNCHANGED -> false
            else -> true
        }
        val selfMatchesQuery = query.isEmpty() || node.path.lowercase(Locale.ROOT).contains(query)

        var anyChildIncluded = false
        for (child in node.children.values) {
            if (dfs(child)) {
                anyChildIncluded = true
            }
        }
        val include = (selfMatchesMode && selfMatchesQuery) || anyChildIncluded
        if (include && node.path.isNotEmpty()) {
            included += node.path
        }
        return include
    }

    dfs(root)
    return included
}

/**
 * Reads the next key from [input], returning `null` on end of stream.
 *
 * Multi-byte UTF-8 sequences are decoded into a single [DiveKey.Char] (or [DiveKey.Text] for code points
 * outside the BMP). Unmapped control bytes and malformed UTF-8 are skipped so they never reach the filter
 * query or the terminal.
 */
internal tailrec fun readKey(input: InputStream): DiveKey? {
    val b = input.read()
    if (b == -1) return null
    val key = when (b) {
        3 -> DiveKey.CtrlC
        1 -> DiveKey.CtrlA
        21 -> DiveKey.CtrlU
        6 -> DiveKey.CtrlF
        9 -> DiveKey.Tab
        10, 13 -> DiveKey.Enter
        32 -> DiveKey.Space
        127, 8 -> DiveKey.Backspace
        27 -> readEscapeSequence(input)
        in 0x20..0x7E -> DiveKey.Char(b.toChar())
        in 0xC2..0xF4 -> decodeUtf8(b, input)
        else -> null // unmapped control byte, stray continuation byte or invalid lead byte
    }
    return key ?: readKey(input)
}

/** Decodes the UTF-8 sequence started by [lead]; returns `null` for malformed or non-printable code points. */
private fun decodeUtf8(lead: Int, input: InputStream): DiveKey? {
    val (continuationCount, initial) = when {
        lead < 0xE0 -> 1 to (lead and 0x1F)
        lead < 0xF0 -> 2 to (lead and 0x0F)
        else -> 3 to (lead and 0x07)
    }
    var codePoint = initial
    repeat(continuationCount) {
        val next = input.read()
        if (next == -1 || next and 0xC0 != 0x80) return null
        codePoint = (codePoint shl 6) or (next and 0x3F)
    }
    val minimum = when (continuationCount) {
        1 -> 0x80
        2 -> 0x800
        else -> 0x10000
    }
    val valid = codePoint >= minimum && codePoint <= Character.MAX_CODE_POINT && codePoint !in 0xD800..0xDFFF
    if (!valid || Character.isISOControl(codePoint)) return null
    return if (Character.isBmpCodePoint(codePoint)) {
        DiveKey.Char(codePoint.toChar())
    } else {
        DiveKey.Text(String(Character.toChars(codePoint)))
    }
}

/**
 * Decodes what follows an ESC byte: [DiveKey.Escape] only for a lone ESC, the key of a known CSI/SS3 sequence
 * (arrows, Home/End, Page keys, whatever Ctrl/Shift modifiers they carry, as [toDiveKey] maps them), and `null`
 * (ignored, like [toDiveKey] ignores them) for other sequences (function keys, Delete, ...) and Alt combinations, so
 * they do not clear the filter as Escape would.
 */
private fun readEscapeSequence(input: InputStream): DiveKey? {
    if (input.available() == 0) {
        // Brief check for trailing escape sequence bytes
        Thread.sleep(15)
        if (input.available() == 0) return DiveKey.Escape
    }
    val next = input.read()
    if (next == -1) return DiveKey.Escape
    // ESC followed by another byte: Alt+key
    if (next != '['.code && next != 'O'.code) return null
    val seq = StringBuilder()
    while (true) {
        val c = input.read()
        if (c == -1) return null
        val ch = c.toChar()
        seq.append(ch)
        if (ch.isLetter() || ch == '~') break
        if (seq.length > 8) return null
    }
    // drop modifier parameters: "1;5A" (Ctrl+Up) is "A", "5;5~" (Ctrl+PageUp) is "5~"
    val final = seq.last()
    val params = seq.dropLast(1).split(';')
    val key = if (final == '~') "${params.first()}~" else final.toString()
    return when (key) {
        "A" -> DiveKey.Up
        "B" -> DiveKey.Down
        "C" -> DiveKey.Right
        "D" -> DiveKey.Left
        "H", "1~", "7~" -> DiveKey.Home
        "F", "4~", "8~" -> DiveKey.End
        "5~" -> DiveKey.PageUp
        "6~" -> DiveKey.PageDown
        else -> null
    }
}

/**
 * Maps a Mordant [KeyboardEvent] to the [DiveKey] it stands for, or `null` for keys dive has no binding for (function
 * keys, Delete, Shift+Tab, Alt combinations, other Ctrl combinations), which are then ignored. Arrow, Home/End and
 * Page keys map regardless of Ctrl/Shift. Printable text maps to [DiveKey.Char] (or [DiveKey.Text] outside the BMP)
 * like [readKey] does; control characters never reach the filter query.
 */
internal fun KeyboardEvent.toDiveKey(): DiveKey? {
    if (alt) return null
    return when (key) {
        "ArrowUp" -> DiveKey.Up

        "ArrowDown" -> DiveKey.Down

        "ArrowLeft" -> DiveKey.Left

        "ArrowRight" -> DiveKey.Right

        "PageUp" -> DiveKey.PageUp

        "PageDown" -> DiveKey.PageDown

        "Home" -> DiveKey.Home

        "End" -> DiveKey.End

        "Tab" -> DiveKey.Tab.takeUnless { shift || ctrl }

        "Enter" -> DiveKey.Enter.takeUnless { ctrl }

        "Backspace" -> DiveKey.Backspace.takeUnless { ctrl }

        "Escape" -> DiveKey.Escape

        else if ctrl -> when (key) {
            "c" -> DiveKey.CtrlC
            "a" -> DiveKey.CtrlA
            "u" -> DiveKey.CtrlU
            "f" -> DiveKey.CtrlF
            else -> null
        }

        " " -> DiveKey.Space

        else -> printableKey(key)
    }
}

/** [text] as a single printable code point, `null` for named keys ("Delete", "F1", ...) and control characters. */
private fun printableKey(text: String): DiveKey? {
    if (text.isEmpty()) return null
    val codePoint = text.codePointAt(0)
    if (Character.charCount(codePoint) != text.length || Character.isISOControl(codePoint)) return null
    return if (Character.isBmpCodePoint(codePoint)) DiveKey.Char(text[0]) else DiveKey.Text(text)
}

internal object DiveTui {
    /** One poll of the key source: a key, nothing within the poll interval, or the end of input. */
    internal sealed interface Polled {
        data class Key(val key: DiveKey) : Polled
        data object Nothing : Polled
        data object Eof : Polled
    }

    /** Where dive reads keys and the terminal size from while the terminal is in raw mode. */
    internal interface KeySource : AutoCloseable {
        /** Waits up to [POLL_INTERVAL] for the next key. */
        fun poll(): Polled

        /** The terminal's current width and height. */
        fun size(): Pair<Int, Int>

        /** Leaves raw mode; safe to call more than once (the shutdown hook and the normal exit both call it). */
        override fun close()
    }

    /**
     * The normal case, stdin is the terminal: Mordant switches it to raw mode and reads and decodes the keys natively
     * (termios through its GraalVM FFI interface in the native image, FFM or JNA on the JVM), so no `stty` is needed.
     */
    private class MordantKeySource(private val terminal: Terminal, private val rawMode: RawModeScope) : KeySource {
        private val closed = AtomicBoolean(false)

        override fun poll(): Polled {
            val event = rawMode.readKeyOrNull(POLL_INTERVAL) ?: return Polled.Nothing
            return event.toDiveKey()?.let(Polled::Key) ?: Polled.Nothing
        }

        override fun size(): Pair<Int, Int> {
            val size = terminal.updateSize()
            return frameSize(size.width, size.height)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                val _ = runCatching { rawMode.close() }
            }
        }
    }

    /**
     * Stdin is not the terminal (e.g. the image archive is piped in: `cat img.tar | kirc dive oci-archive:-`): Mordant
     * can only put stdin into raw mode, so the controlling terminal `/dev/tty` is switched with `stty` and read here.
     */
    private class SttyKeySource(private val terminal: Terminal, private val savedStty: String) : KeySource {
        private val closed = AtomicBoolean(false)
        private val tty = File("/dev/tty")
        private val input: InputStream = if (tty.exists() && tty.canRead()) FileInputStream(tty) else System.`in`
        private val events = LinkedBlockingQueue<Polled>()
        private val readerThread = Thread.ofVirtual().name("kirc-dive-input").start {
            try {
                while (true) {
                    val key = readKey(input)
                    if (key == null) {
                        events.put(Polled.Eof)
                        break
                    }
                    events.put(Polled.Key(key))
                }
            } catch (_: Throwable) {
                events.offer(Polled.Eof)
            }
        }

        init {
            runStty("raw", "-echo", "-ixon")
        }

        override fun poll(): Polled = events.poll(POLL_INTERVAL.inWholeMilliseconds, TimeUnit.MILLISECONDS) ?: Polled.Nothing

        override fun size(): Pair<Int, Int> {
            val sttySize = runStty("size")?.split(' ')?.mapNotNull(String::toIntOrNull)
            if (sttySize != null && sttySize.size == 2 && sttySize.all { it > 0 }) {
                val (rows, cols) = sttySize
                return cols to rows
            }
            return frameSize(terminal.size.width, terminal.size.height)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                readerThread.interrupt()
                runStty(savedStty)
                if (input !== System.`in`) {
                    val _ = runCatching { input.close() }
                }
            }
        }
    }

    /**
     * Runs the interactive explorer for [analysis] until the user quits.
     *
     * Frames are written to stdout while keys are read from the terminal, so stdout must be a terminal: when
     * [stdoutIsTerminal] reports otherwise (e.g. `kirc dive img > out.txt` or `kirc dive img | head`) this fails with a
     * [CliExecutionError] before the terminal is switched to raw mode, instead of writing escape sequences into the
     * file or pipe while the terminal sits in raw mode.
     *
     * Keys come from stdin through Mordant's raw mode ([MordantKeySource]); only when stdin is not the terminal (an
     * archive piped in) does it fall back to `stty` on `/dev/tty` ([SttyKeySource]).
     */
    suspend fun run(analysis: DiveAnalysis, stdoutIsTerminal: () -> Boolean = ::isStdoutTerminal) =
        runView(DiveView(DiveState(analysis)), "dive", "--ci or --json", stdoutIsTerminal)

    /**
     * Runs [view] until the user quits, like [run] does for dive. [command] and [alternatives] name the command and its
     * non-interactive options in the error when there is no terminal.
     */
    suspend fun runView(view: TuiView, command: String, alternatives: String, stdoutIsTerminal: () -> Boolean = ::isStdoutTerminal) {
        requireStdoutTerminal(stdoutIsTerminal, command, alternatives)
        val terminal = Terminal()
        val out = System.out

        val keys = openKeySource(terminal)
            ?: throw CliExecutionError(
                "interactive 'kirc $command' needs a terminal on stdin, or 'stty' when stdin is redirected (use $alternatives)",
                statusCode = 2,
            )
        val screen = DiveScreen(out, keys)
        val restoreHook = Thread { screen.restore() }
        Runtime.getRuntime().addShutdownHook(restoreHook)

        try {
            screen.enter()
            explore(view, keys, screen, terminal)
        } finally {
            val _ = runCatching { Runtime.getRuntime().removeShutdownHook(restoreHook) }
            screen.restore()
        }
    }

    /**
     * The alternate screen dive draws on: [enter] switches to it, [draw] writes a frame, and [restore] leaves raw mode
     * and the alternate screen; the shutdown hook and the normal exit both call [restore]. Drawing and restoring hold
     * one lock, and nothing is drawn once the terminal was restored, so a frame never lands on the main screen when a
     * shutdown restores the terminal while the loop is still running.
     */
    internal class DiveScreen(private val out: PrintStream, private val keys: KeySource) {
        private val lock = ReentrantLock()

        @Volatile
        var restored: Boolean = false
            private set

        fun enter() {
            out.print("\u001B[?1049h\u001B[?25l\u001B[?7l")
            out.flush()
        }

        fun draw(frame: String) = lock.withLock {
            if (!restored) {
                out.print(frame)
                out.flush()
            }
        }

        fun restore() = lock.withLock {
            if (!restored) {
                restored = true
                keys.close()
                out.print(RESTORE_SEQUENCE)
                out.flush()
            }
        }
    }

    /**
     * Renders [state] on [screen] and handles the keys from [keys] until the user quits, the input ends, or [screen]
     * was restored by a shutdown. A cancel of the command (Ctrl+C, SIGTERM, see [cancelOnShutdown]) ends it at the
     * next poll with a `CancellationException`, so the process does not wait out the shutdown grace period.
     */
    internal suspend fun explore(state: DiveState, keys: KeySource, screen: DiveScreen, terminal: Terminal) =
        explore(DiveView(state), keys, screen, terminal)

    /** Renders [view] on [screen] and handles the keys from [keys], see the overload for a [DiveState]. */
    internal suspend fun explore(view: TuiView, keys: KeySource, screen: DiveScreen, terminal: Terminal) {
        var lastWidth = -1
        var lastHeight = -1
        var needsRender = true

        while (!screen.restored) {
            currentCoroutineContext().ensureActive()
            val (width, height) = keys.size()
            val resized = width != lastWidth || height != lastHeight
            if (resized) {
                lastWidth = width
                lastHeight = height
                needsRender = true
            }

            if (needsRender) {
                val frame = buildString {
                    if (resized) append("\u001B[2J")
                    append(view.render(width, height, terminal))
                }
                screen.draw(frame)
                needsRender = false
            }

            when (val polled = keys.poll()) {
                Polled.Nothing -> continue

                Polled.Eof -> break

                is Polled.Key -> {
                    if (!view.handleKey(polled.key, width, height)) break
                    needsRender = true
                }
            }
        }
    }

    /** Mordant's raw mode when stdin is the terminal, else `stty` on `/dev/tty`; `null` when neither is available. */
    private fun openKeySource(terminal: Terminal): KeySource? {
        if (terminal.terminalInfo.inputInteractive) {
            val rawMode = runCatching { terminal.enterRawModeOrNull() }.getOrNull()
            if (rawMode != null) return MordantKeySource(terminal, rawMode)
        }
        val savedStty = runStty("-g") ?: return null
        return SttyKeySource(terminal, savedStty)
    }

    /**
     * Throws a [CliExecutionError] (exit code 2) unless [stdoutIsTerminal]: the explorer draws its frames on stdout.
     * `kirc dive` checks this before it loads the image, so `kirc dive img > out.txt` fails at once.
     */
    fun requireStdoutTerminal(
        stdoutIsTerminal: () -> Boolean = ::isStdoutTerminal,
        command: String = "dive",
        alternatives: String = "--ci or --json",
    ) {
        if (!stdoutIsTerminal()) {
            throw CliExecutionError(
                "interactive 'kirc $command' needs a terminal, but stdout is not a terminal (use $alternatives when redirecting output)",
                statusCode = 2,
            )
        }
    }

    /**
     * Whether this process's stdout is a terminal (`isatty(1)` through Mordant's terminal interface), so a piped stdin
     * (e.g. `oci-archive:-`) does not count against it.
     */
    internal fun isStdoutTerminal(): Boolean = runCatching { Terminal().terminalInfo.outputInteractive }.getOrDefault(false)

    /**
     * The frame size for a terminal of [width] x [height]: the real size, also below 80x24 ([renderFrame] applies its
     * own floor of 50x16), so no row is drawn below the last visible one; 80x24 only when the size is unknown.
     */
    internal fun frameSize(width: Int, height: Int): Pair<Int, Int> =
        if (width <= 0 || height <= 0) FALLBACK_WIDTH to FALLBACK_HEIGHT else width to height

    private fun runStty(vararg args: String): String? = runCatching {
        val tty = File("/dev/tty")
        val pb = ProcessBuilder(listOf("stty") + args)
        if (tty.exists()) {
            pb.redirectInput(tty)
        } else {
            pb.redirectInput(ProcessBuilder.Redirect.INHERIT)
        }
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText().trim()
        val exit = proc.waitFor()
        if (exit == 0) output.ifEmpty { null } else null
    }.getOrNull()

    /** Leaves the alternate screen and shows the cursor again. */
    internal const val RESTORE_SEQUENCE = "\u001B[?7h\u001B[?25h\u001B[?1049l"

    private val POLL_INTERVAL = 100.milliseconds
    private const val FALLBACK_WIDTH = 80
    private const val FALLBACK_HEIGHT = 24
}

internal const val STACKED_LAYOUT_THRESHOLD = 110

private fun computePageSizes(width: Int, height: Int, layerCount: Int = Int.MAX_VALUE): Pair<Int, Int> {
    val w = width.coerceAtLeast(50)
    val h = height.coerceAtLeast(16)
    val bodyHeight = h - 1
    return if (w < STACKED_LAYOUT_THRESHOLD) {
        val maxLayers = (bodyHeight * 0.30).toInt().coerceIn(4, (bodyHeight - 10).coerceAtLeast(4))
        val layersHeight = minOf(maxLayers, (layerCount + 2).coerceAtLeast(3))
        val detailsHeight = (bodyHeight * 0.20).toInt().coerceIn(4, 7)
        val filesHeight = (bodyHeight - layersHeight - detailsHeight).coerceAtLeast(6)
        val layersPage = (layersHeight - 2).coerceAtLeast(2)
        val filesPage = (filesHeight - if (filesHeight >= 8) 4 else 2).coerceAtLeast(3)
        layersPage to filesPage
    } else {
        val layersHeight = sideBySideLayersHeight(bodyHeight, layerCount)
        val layersPage = (layersHeight - 2).coerceAtLeast(3)
        val filesPage = (bodyHeight - if (bodyHeight >= 8) 4 else 2).coerceAtLeast(4)
        layersPage to filesPage
    }
}

/**
 * Height of the layers pane in the side-by-side layout. Shrinks to fit when there are fewer layers
 * than the budget, and clamps the upper bound so short terminals (body height below 17 rows) never
 * produce an empty range.
 */
private fun sideBySideLayersHeight(bodyHeight: Int, layerCount: Int = Int.MAX_VALUE): Int {
    val maxHeight = (bodyHeight * 0.42).toInt().coerceIn(5, (bodyHeight - 12).coerceAtLeast(5))
    return minOf(maxHeight, (layerCount + 2).coerceAtLeast(3))
}

internal fun renderFrame(
    state: DiveState,
    width: Int,
    height: Int,
    terminal: Terminal = Terminal(ansiLevel = AnsiLevel.TRUECOLOR),
): String {
    val w = width.coerceAtLeast(50)
    val h = height.coerceAtLeast(16)
    state.lastRenderWidth = w
    if (w < STACKED_LAYOUT_THRESHOLD) {
        return renderStackedFrame(state, w, h, terminal)
    }
    val autoLeftWidth = minOf(computeAutoLeftWidth(state.analysis), (w * 0.48).toInt())
    val desiredLeftWidth = state.splitPercent?.let { w * it / 100 } ?: autoLeftWidth
    val maxLeftWidth = maxLeftPaneWidth(w)
    val leftWidth = desiredLeftWidth.coerceIn(30, maxLeftWidth)
    state.lastLeftWidth = leftWidth
    val rightWidth = (w - leftWidth - 1).coerceAtLeast(24)
    val bodyHeight = h - 1

    val layersHeight = sideBySideLayersHeight(bodyHeight, state.analysis.layers.size)
    val sepAfterLayers = if (bodyHeight - layersHeight >= 12) 1 else 0
    val remainingAfterLayers = (bodyHeight - layersHeight - sepAfterLayers).coerceAtLeast(1)

    val maxLayerDetailsContent = maxLayerDetailsContentLines(state.analysis, leftWidth)
    val maxLayerDetails = minOf(
        (bodyHeight * 0.32).toInt().coerceAtLeast(8),
        (remainingAfterLayers - 6).coerceAtLeast(4),
    )
    val layerDetailsHeight = (1 + maxLayerDetailsContent).coerceIn(minOf(4, maxLayerDetails), maxLayerDetails)
    val sepAfterLayerDetails = if (remainingAfterLayers - layerDetailsHeight >= 7) 1 else 0
    val imageDetailsHeight = (remainingAfterLayers - layerDetailsHeight - sepAfterLayerDetails).coerceAtLeast(1)

    val blankRow = " ".repeat(leftWidth)
    val leftLines = ArrayList<String>(bodyHeight)
    leftLines += renderLayersPane(state, leftWidth, layersHeight, terminal)
    if (sepAfterLayers > 0) leftLines += blankRow
    leftLines += renderLayerDetailsPane(state, leftWidth, layerDetailsHeight, terminal)
    if (sepAfterLayerDetails > 0) leftLines += blankRow
    leftLines += renderImageDetailsPane(state, leftWidth, imageDetailsHeight, terminal)

    val rightLines = renderFilesPane(state, rightWidth, bodyHeight, terminal)

    val sb = StringBuilder(w * h * 2)
    sb.append("\u001B[H")
    val sep = style(gray, "│", terminal)
    for (row in 0 until bodyHeight) {
        val left = leftLines.getOrElse(row) { " ".repeat(leftWidth) }
        val right = rightLines.getOrElse(row) { " ".repeat(rightWidth) }
        sb.append("\u001B[${row + 1};1H").append(left)
        sb.append("\u001B[${row + 1};${leftWidth + 1}H").append(sep).append(right).append("\u001B[K")
    }
    sb.append("\u001B[$h;1H")
    sb.append(renderFooter(state, w, terminal)).append("\u001B[K")
    if (state.showHelpPopup) {
        sb.append(renderHelpPopup(w, h, terminal))
    }
    return sb.toString()
}

private fun maxLeftPaneWidth(totalWidth: Int): Int = (totalWidth - (totalWidth * 0.45).toInt().coerceAtLeast(40)).coerceAtLeast(30)

private fun renderStackedFrame(state: DiveState, width: Int, height: Int, terminal: Terminal): String {
    val bodyHeight = height - 1
    val lines = if (state.showStackedDetails || state.focus == FocusPane.IMAGE_DETAILS) {
        val maxLayerDetailsContent = maxLayerDetailsContentLines(state.analysis, width)
        val maxLayerDetails = (bodyHeight * 0.35).toInt().coerceIn(6, 12)
        val layerDetailsHeight = (1 + maxLayerDetailsContent).coerceIn(minOf(4, maxLayerDetails), maxLayerDetails)
        val sepAfterLayerDetails = if (bodyHeight - layerDetailsHeight >= 9) 1 else 0
        val imageDetailsHeight = (bodyHeight - layerDetailsHeight - sepAfterLayerDetails).coerceAtLeast(8)
        buildList {
            addAll(renderLayerDetailsPane(state, width, layerDetailsHeight, terminal))
            if (sepAfterLayerDetails > 0) add(" ".repeat(width))
            addAll(renderImageDetailsPane(state, width, imageDetailsHeight, terminal))
        }
    } else {
        val maxLayers = (bodyHeight * 0.30).toInt().coerceIn(4, (bodyHeight - 10).coerceAtLeast(4))
        val layersHeight = minOf(maxLayers, (state.analysis.layers.size + 2).coerceAtLeast(3))
        val detailsHeight = (bodyHeight * 0.20).toInt().coerceIn(4, 7)
        val filesHeight = (bodyHeight - layersHeight - detailsHeight).coerceAtLeast(6)
        renderLayersPane(state, width, layersHeight, terminal) +
            renderCompactSummaryPane(state, width, detailsHeight, terminal) +
            renderFilesPane(state, width, filesHeight, terminal)
    }

    val sb = StringBuilder(width * height * 2)
    sb.append("\u001B[H")
    for (row in 0 until bodyHeight) {
        sb.append("\u001B[${row + 1};1H")
        sb.append(lines.getOrElse(row) { " ".repeat(width) }).append("\u001B[K")
    }
    sb.append("\u001B[$height;1H")
    sb.append(renderFooter(state, width, terminal)).append("\u001B[K")
    if (state.showHelpPopup) {
        sb.append(renderHelpPopup(width, height, terminal))
    }
    return sb.toString()
}

private fun renderCompactSummaryPane(state: DiveState, width: Int, height: Int, terminal: Terminal): List<String> {
    val lines = ArrayList<String>(height)
    lines += paneTitle("Details (d: full)", false, width, terminal)
    val a = state.analysis
    val layer = state.currentLayer
    val effStr = "%.1f%%".format(Locale.ROOT, a.efficiencyPercent)
    val details = ArrayList<String>()
    val summaryText = "${sanitizeForTerminal(a.imageName)} (${platformText(a)}) | ${ProgressRenderer.formatBytes(a.totalSizeBytes)} | " +
        "Eff: $effStr | Wasted: ${ProgressRenderer.formatBytes(a.wastedBytes)}"
    details += kvLine("Image:", summaryText, width, terminal)
    if (layer != null) {
        details += kvLine(
            "Layer #${layer.index}:",
            "${ProgressRenderer.formatBytes(layer.sizeBytes)} | +${layer.addedCount} ~${layer.modifiedCount} -${layer.removedCount} | ${layer.digest}",
            width,
            terminal,
        )
        details += kvLine("Command:", commandText(layer), width, terminal)
    }
    val contentRows = (height - 1).coerceAtLeast(0)
    for (i in 0 until contentRows) {
        lines += details.getOrElse(i) { " ".repeat(width) }
    }
    return lines
}

private fun computeAutoLeftWidth(analysis: DiveAnalysis): Int {
    val maxLayerRow = analysis.layers.maxOfOrNull { 17 + commandText(it).length } ?: 48
    val maxDigestRow = 8 + analysis.digest.length
    val maxImageRow = 7 + analysis.imageName.length
    return maxOf(maxLayerRow, maxDigestRow, maxImageRow, 52) + 2
}

private fun renderLayersPane(state: DiveState, width: Int, height: Int, terminal: Terminal): List<String> {
    val lines = ArrayList<String>(height)
    val active = state.focus == FocusPane.LAYERS
    lines += paneTitle("Layers", active, width, terminal)
    if (height < 2) return lines

    val headerText = padTruncate("  #  Size      Command", width)
    lines += style(terminal, headerText) { bold(it) }

    val contentRows = (height - 2).coerceAtLeast(0)
    val layers = state.analysis.layers
    if (contentRows > 0 && layers.isNotEmpty()) {
        state.layerScroll = adjustScroll(state.selectedLayerIndex, state.layerScroll, contentRows, layers.size)
    }
    val maxLayerBytes = layers.maxOfOrNull { it.sizeBytes }?.coerceAtLeast(1L) ?: 1L

    for (i in 0 until contentRows) {
        val layerIdx = state.layerScroll + i
        val layer = layers.getOrNull(layerIdx)
        if (layer == null) {
            lines += " ".repeat(width)
            continue
        }
        val isSelected = layerIdx == state.selectedLayerIndex
        val bar = layerBar(layer.sizeBytes, maxLayerBytes, terminal, isSelected)
        val idxText = "#${layer.index}".padStart(3)
        val sizeText = ProgressRenderer.formatBytes(layer.sizeBytes).padStart(8)
        val cmdWidth = (width - 17).coerceAtLeast(4)
        val cmdText = truncatePlain(commandText(layer), cmdWidth).padEnd(cmdWidth)
        val rowText = "$idxText $sizeText  $cmdText"
        val styledRow = if (isSelected) {
            style(terminal, rowText) { inverse(it) }
        } else {
            rowText
        }
        lines += "$bar$styledRow"
    }
    return lines
}

private fun layerBar(sizeBytes: Long, maxBytes: Long, terminal: Terminal, selected: Boolean): String {
    val ratio = sizeBytes.toDouble() / maxBytes.toDouble()
    val color = when {
        ratio >= 0.6 -> magenta
        ratio >= 0.2 -> yellow
        else -> green
    }
    val ch = if (selected) "█" else "▌"
    return style(color, " $ch ", terminal)
}

private fun maxLayerDetailsContentLines(analysis: DiveAnalysis, width: Int): Int {
    if (analysis.layers.isEmpty()) return 1
    val cmdPrefixLen = "Command: ".length
    val firstMax = (width - cmdPrefixLen).coerceAtLeast(1)
    return analysis.layers.maxOf { layer ->
        val cmd = commandText(layer)
        val cmdLines = if (cmd.length <= firstMax) 1 else 1 + wrapText(cmd.substring(firstMax), width).size
        3 + cmdLines
    }
}

private fun buildLayerDetailsLines(state: DiveState, width: Int, terminal: Terminal): List<String> {
    val layer = state.currentLayer ?: return listOf(padTruncate("(no layers)", width))
    val list = ArrayList<String>()
    list += kvLine("Digest:", layer.digest, width, terminal)
    list += kvLine("Size:", "${ProgressRenderer.formatBytes(layer.sizeBytes)} (${layer.sizeBytes} bytes)", width, terminal)
    list +=
        kvLine(
            "Compressed:",
            "${ProgressRenderer.formatBytes(layer.compressedSizeBytes)} (${layer.compressedSizeBytes} bytes)",
            width,
            terminal,
        )
    list += kvLine(
        "Changes:",
        "+${layer.addedCount} added, ~${layer.modifiedCount} modified, -${layer.removedCount} removed",
        width,
        terminal,
    )
    val cmdPrefix = "Command: "
    val firstMax = (width - cmdPrefix.length).coerceAtLeast(1)
    val cmd = commandText(layer)
    if (cmd.length <= firstMax) {
        val pad = (width - cmdPrefix.length - cmd.length).coerceAtLeast(0)
        list += "${style(gray, cmdPrefix, terminal)}$cmd${" ".repeat(pad)}"
    } else {
        list += "${style(gray, cmdPrefix, terminal)}${cmd.substring(0, firstMax)}"
        for (chunk in wrapText(cmd.substring(firstMax), width)) {
            list += padTruncate(chunk, width)
        }
    }
    return list
}

private fun renderLayerDetailsPane(state: DiveState, width: Int, height: Int, terminal: Terminal): List<String> =
    renderLayerDetailsPane(buildLayerDetailsLines(state, width, terminal), width, height, terminal)

private fun renderLayerDetailsPane(details: List<String>, width: Int, height: Int, terminal: Terminal): List<String> {
    val lines = ArrayList<String>(height)
    lines += paneTitle("Layer Details", false, width, terminal)
    val contentRows = (height - 1).coerceAtLeast(0)
    for (i in 0 until contentRows) {
        lines += details.getOrElse(i) { " ".repeat(width) }
    }
    return lines
}

private fun renderImageDetailsPane(state: DiveState, width: Int, height: Int, terminal: Terminal): List<String> {
    val lines = ArrayList<String>(height)
    val active = state.focus == FocusPane.IMAGE_DETAILS
    lines += paneTitle("Image Details", active, width, terminal)
    val a = state.analysis
    val effStr = "%.1f%%".format(Locale.ROOT, a.efficiencyPercent)
    val effColor = when {
        a.efficiencyPercent >= 95.0 -> green
        a.efficiencyPercent >= 80.0 -> yellow
        else -> red
    }

    val details = ArrayList<String>()
    details += kvLine("Image:", sanitizeForTerminal(a.imageName), width, terminal)
    details += kvLine("Platform:", platformText(a), width, terminal)
    details += kvLine("Total Size:", "${ProgressRenderer.formatBytes(a.totalSizeBytes)} (${a.totalSizeBytes} bytes)", width, terminal)
    details += kvLine("Wasted:", "${ProgressRenderer.formatBytes(a.wastedBytes)} (${a.wastedBytes} bytes)", width, terminal)
    val effLabel = style(gray, "Efficiency: ", terminal)
    val effVal = style(effColor, effStr, terminal)
    details += padAnsi("$effLabel$effVal", 12 + effStr.length, width)

    if (a.layers.isNotEmpty()) {
        details += " ".repeat(width)
        details += renderLayerDistributionBar(a.layers, width, terminal)
    }

    if (a.wastedPaths.isNotEmpty()) {
        details += " ".repeat(width)
        details += style(terminal, padTruncate("Top Wasted Paths:", width)) { bold(it) }
        details += style(terminal, padTruncate("Count  Total Space  Path", width)) { bold(it) }
        for (wp in a.wastedPaths) {
            val c = wp.count.toString().padStart(5)
            val s = ProgressRenderer.formatBytes(wp.wastedBytes).padStart(11)
            val pWidth = (width - 20).coerceAtLeast(4)
            details += "$c  $s  ${truncatePlain(sanitizeForTerminal(wp.path), pWidth).padEnd(pWidth)}"
        }
    }

    val contentRows = (height - 1).coerceAtLeast(0)
    state.lastImageDetailsTotalLines = details.size
    state.lastImageDetailsPageSize = contentRows.coerceAtLeast(1)
    val maxScroll = (details.size - contentRows).coerceAtLeast(0)
    state.imageDetailsScroll = state.imageDetailsScroll.coerceIn(0, maxScroll)
    for (i in 0 until contentRows) {
        lines += details.getOrElse(state.imageDetailsScroll + i) { " ".repeat(width) }
    }
    return lines
}

private fun renderLayerDistributionBar(layers: List<AnalyzedLayer>, width: Int, terminal: Terminal): List<String> {
    val total = layers.sumOf { it.sizeBytes }.coerceAtLeast(1L)
    val palette = listOf(magenta, cyan, yellow, green)
    val sorted = layers.filter { it.sizeBytes > 0L }.sortedByDescending { it.sizeBytes }
    val top = sorted.take(3)
    val otherBytes = sorted.drop(3).sumOf { it.sizeBytes }

    val barWidth = (width - 2).coerceAtLeast(10)
    val barSb = StringBuilder()
    var usedCells = 0
    for ((idx, layer) in top.withIndex()) {
        val cells = ((layer.sizeBytes.toDouble() / total.toDouble()) * barWidth).toInt().coerceAtLeast(1)
            .coerceAtMost(barWidth - usedCells)
        if (cells > 0) {
            barSb.append(style(palette[idx % palette.size], "█".repeat(cells), terminal))
            usedCells += cells
        }
    }
    if (usedCells < barWidth) {
        barSb.append(style(gray, "░".repeat(barWidth - usedCells), terminal))
    }

    val legendLines = ArrayList<String>()
    for ((idx, layer) in top.withIndex()) {
        val pct = (layer.sizeBytes * 100.0 / total).toInt()
        val shortCmd = summarizeLayerCommand(commandText(layer))
        val sizeText = ProgressRenderer.formatBytes(layer.sizeBytes)
        val label = " #${layer.index} $sizeText ($pct%) $shortCmd"
        val maxLabel = (width - 1).coerceAtLeast(1)
        val truncated = truncatePlain(label, maxLabel)
        val pad = (width - 1 - truncated.length).coerceAtLeast(0)
        legendLines += "${style(palette[idx % palette.size], "■", terminal)}$truncated${" ".repeat(pad)}"
    }
    if (otherBytes > 0L) {
        val pct = (otherBytes * 100.0 / total).toInt()
        val sizeText = ProgressRenderer.formatBytes(otherBytes)
        val label = " other $sizeText ($pct%)"
        val maxLabel = (width - 1).coerceAtLeast(1)
        val truncated = truncatePlain(label, maxLabel)
        val pad = (width - 1 - truncated.length).coerceAtLeast(0)
        legendLines += "${style(gray, "■", terminal)}$truncated${" ".repeat(pad)}"
    }

    return listOf(
        style(terminal, padTruncate("Layer Size Distribution:", width)) { bold(it) },
        "$barSb${" ".repeat((width - barWidth).coerceAtLeast(0))}",
    ) + legendLines
}

private fun summarizeLayerCommand(command: String): String {
    var s = command.removeSuffix("# buildkit").trim()
    s = s.replace(Regex("--(?:chown|chmod|from|link)=\\S+\\s*"), "")
    return s.replace(Regex("\\s+"), " ").trim()
}

/**
 * Upper bound for the files pane's UID:GID column: two 32-bit ids (10 digits each) plus the colon.
 * Anything longer is cut with an ellipsis so a truncated id never reads as a different, valid one.
 */
private const val MAX_UID_GID_WIDTH = 21

private fun renderFilesPane(state: DiveState, width: Int, height: Int, terminal: Terminal): List<String> {
    val lines = ArrayList<String>(height)
    val active = state.focus == FocusPane.FILES
    val modeLabel = if (state.viewMode == TreeViewMode.AGGREGATED) "Aggregated" else "Layer Changes"
    val sortLabel = if (state.sortMode == SortMode.NAME) "Name" else "Size"
    val filterBadge = if (state.filterQuery.isNotEmpty()) " | /${state.filterQuery}" else ""
    lines += paneTitle("Current Layer Contents [$modeLabel | $sortLabel$filterBadge]", active, width, terminal)
    if (height < 2) return lines

    val rows = state.visibleRows()
    val showPerm = width >= 58
    val showUidGid = width >= 66
    val uidGidWidth = if (showUidGid) {
        rows.maxOfOrNull { "${it.node.uid}:${it.node.gid}".length }?.coerceIn(7, MAX_UID_GID_WIDTH) ?: 7
    } else {
        0
    }
    val metaHeader = buildString {
        if (showPerm) append("Permission ")
        if (showUidGid) append("${"UID:GID".padStart(uidGidWidth)} ")
        append("${"Size".padStart(9)}  Filetree")
    }
    val header = padTruncate(metaHeader, width)
    lines += style(terminal, header) { bold(it) }

    val hasSelectedFooter = height >= 8
    val contentRows = (height - 2 - if (hasSelectedFooter) 2 else 0).coerceAtLeast(0)
    for (i in 0 until contentRows) {
        val rowIdx = state.fileScroll + i
        val row = rows.getOrNull(rowIdx)
        if (row == null) {
            lines += " ".repeat(width)
            continue
        }
        val isSelected = active && rowIdx == state.selectedFileIndex
        lines += formatFileRow(row, width, showPerm, uidGidWidth, isSelected, terminal)
    }
    if (hasSelectedFooter) {
        lines += style(gray, "─".repeat(width), terminal)
        val selected = rows.getOrNull(state.selectedFileIndex)?.node
        lines += if (selected == null) {
            " ".repeat(width)
        } else {
            val changeBadge = when (selected.change) {
                ChangeType.ADDED -> style(green, "[+]", terminal)
                ChangeType.MODIFIED -> style(yellow, "[M]", terminal)
                ChangeType.REMOVED -> style(red, "[-]", terminal)
                ChangeType.UNCHANGED -> style(gray, "[ ]", terminal)
            }
            val link = selected.linkName
            val linkInfo = if (selected.isSymlink && link != null) " -> ${sanitizeForTerminal(link)}" else ""
            val sizeInfo = "${ProgressRenderer.formatBytes(selected.size)}, ${selected.size} bytes"
            val detail = " /${sanitizeForTerminal(selected.path)}$linkInfo  ($sizeInfo, uid:gid ${selected.uid}:${selected.gid})"
            val maxDetail = (width - 4).coerceAtLeast(1)
            val truncated = truncatePlain(detail, maxDetail)
            val pad = (width - 3 - truncated.length).coerceAtLeast(0)
            "$changeBadge$truncated${" ".repeat(pad)}"
        }
    }
    return lines
}

@Suppress("LongParameterList") // one row and the view settings it is drawn with
private fun formatFileRow(
    row: VisibleTreeRow,
    width: Int,
    showPerm: Boolean,
    uidGidWidth: Int,
    isSelected: Boolean,
    terminal: Terminal,
): String {
    val node = row.node
    val sizeText = ProgressRenderer.formatBytes(node.size).padStart(9)
    val metaPlain = buildString {
        if (showPerm) append(formatUnixMode(node.mode, node.isDir, node.isSymlink)).append(' ')
        if (uidGidWidth > 0) append(truncatePlain("${node.uid}:${node.gid}", uidGidWidth).padStart(uidGidWidth)).append(' ')
        append(sizeText).append("  ")
    }
    val treeWidth = (width - metaPlain.length).coerceAtLeast(6)

    val marker = when (node.change) {
        ChangeType.ADDED -> "+"
        ChangeType.MODIFIED -> "M"
        ChangeType.REMOVED -> "-"
        ChangeType.UNCHANGED -> " "
    }
    val expandGlyph = when {
        !node.isDir -> ""
        row.isExpanded -> "▾ "
        else -> "▸ "
    }
    val link = node.linkName
    val suffix = if (node.isSymlink && link != null) " -> ${sanitizeForTerminal(link)}" else ""
    val namePart = "$expandGlyph${sanitizeForTerminal(node.name)}$suffix"
    val availableName = (treeWidth - row.treePrefix.length - 2).coerceAtLeast(1)
    val truncatedName = truncatePlain(namePart, availableName)
    val padRight = (treeWidth - row.treePrefix.length - 2 - truncatedName.length).coerceAtLeast(0)

    if (isSelected) {
        val plain = "$metaPlain${row.treePrefix}$marker $truncatedName${" ".repeat(padRight)}"
        return style(terminal, plain.take(width).padEnd(width)) { inverse(it) }
    }

    val nameColor: TextStyle? = when (node.change) {
        ChangeType.ADDED -> green
        ChangeType.MODIFIED -> yellow
        ChangeType.REMOVED -> red
        ChangeType.UNCHANGED -> if (node.isDir) cyan else null
    }
    val styledMeta = style(gray, metaPlain, terminal)
    val styledPrefix = style(gray, row.treePrefix, terminal)
    val styledMarker = when (node.change) {
        ChangeType.ADDED -> style(green, "+", terminal)
        ChangeType.MODIFIED -> style(yellow, "M", terminal)
        ChangeType.REMOVED -> style(red, "-", terminal)
        ChangeType.UNCHANGED -> " "
    }
    val styledName = if (nameColor != null) style(nameColor, truncatedName, terminal) else truncatedName
    return "$styledMeta$styledPrefix$styledMarker $styledName${" ".repeat(padRight)}"
}

private fun renderFooter(state: DiveState, width: Int, terminal: Terminal): String {
    val safeWidth = (width - 1).coerceAtLeast(1)
    if (state.showHelpPopup) {
        return style(cyan, padTruncate(" Press ?, Esc, Enter, or q to close help", safeWidth), terminal)
    }
    if (state.filterActive) {
        val prompt = " Filter: ${state.filterQuery}_   (Enter: apply | Esc: clear)"
        return style(cyan, padTruncate(prompt, safeWidth), terminal)
    }
    val layerPos = if (state.analysis.layers.isNotEmpty()) {
        "Layer ${state.selectedLayerIndex + 1}/${state.analysis.layers.size}"
    } else {
        "Layer 0/0"
    }
    val rowCount = state.visibleRows().size
    val filePos = if (rowCount > 0) "File ${state.selectedFileIndex + 1}/$rowCount" else "File 0/0"
    val stacked = width < STACKED_LAYOUT_THRESHOLD
    val core = if (safeWidth >= 78) {
        listOf(
            " $layerPos  $filePos",
            "Tab: Switch Pane",
            "/: Filter",
            "?: All Keys",
            "q: Quit",
        )
    } else {
        listOf(
            " L${state.selectedLayerIndex + 1}/${state.analysis.layers.size} F${if (rowCount > 0) state.selectedFileIndex + 1 else 0}/$rowCount",
            "Tab:Pane",
            "/:Filter",
            "?:Keys",
            "q:Quit",
        )
    }
    val extras = if (stacked) {
        listOf("d: Details", "a: Layer Diff", "e/c: Expand/Collapse", "u: Toggle Unchanged", "s: Sort")
    } else {
        listOf("a: Layer Diff", "e/c: Expand/Collapse", "u: Toggle Unchanged", "s: Sort", "[/]: Move Split")
    }
    val items = core.toMutableList()
    val insertIdx = items.size - 2
    var currentLen = items.joinToString(" │ ").length
    for (extra in extras) {
        val added = 3 + extra.length
        if (currentLen + added <= safeWidth) {
            items.add(insertIdx + (items.size - core.size), extra)
            currentLen += added
        }
    }
    return style(gray, padTruncate(items.joinToString(" │ "), safeWidth), terminal)
}

private fun renderHelpPopup(width: Int, height: Int, terminal: Terminal): String {
    val entries = listOf(
        "Tab" to "Switch focus (Layers / Filetree / Image Details)",
        "↑ / ↓ or j / k" to "Move selection up / down",
        "PgUp / PgDn" to "Scroll page up / down",
        "Home / End" to "Jump to top / bottom",
        "Enter / Space" to "Expand or collapse directory",
        "→ / l  |  ← / h" to "Expand dir  |  Collapse or parent",
        "e / c" to "Expand all  |  Collapse all",
        "a" to "Toggle Aggregated / Layer Changes",
        "u" to "Toggle unchanged files",
        "s" to "Toggle sort (Name / Size)",
        "/  |  Esc" to "Filter paths  |  Clear filter",
        "[ / ]" to "Move split divider left / right",
        "d" to "Toggle full Details (narrow mode)",
        "?  |  q / Ctrl+C" to "Toggle help  |  Quit",
    )
    return renderKeyPopup(entries, width, height, terminal)
}

/** A centered box listing the key bindings [entries] (keys, description), drawn over a frame of [width] x [height]. */
internal fun renderKeyPopup(entries: List<Pair<String, String>>, width: Int, height: Int, terminal: Terminal): String {
    val boxWidth = (entries.maxOf { it.first.length + it.second.length + 7 }).coerceAtMost(width - 4).coerceAtLeast(36)
    val boxHeight = (entries.size + 4).coerceAtMost(height - 2)
    val startCol = ((width - boxWidth) / 2 + 1).coerceAtLeast(1)
    val startRow = ((height - boxHeight) / 2 + 1).coerceAtLeast(1)
    val innerWidth = boxWidth - 2

    val sb = StringBuilder()
    val title = " Keybindings "
    val topBar = "╭─$title${"─".repeat((innerWidth - title.length - 1).coerceAtLeast(0))}╮"
    sb.append("\u001B[$startRow;${startCol}H").append(style(cyan, topBar, terminal))

    val visibleEntries = (boxHeight - 3).coerceAtLeast(1)
    for (i in 0 until visibleEntries) {
        val row = startRow + 1 + i
        val entry = entries.getOrNull(i)
        val line = if (entry == null) {
            " ".repeat(innerWidth)
        } else {
            val keyCol = entry.first.padEnd(17)
            val descMax = (innerWidth - 2 - keyCol.length).coerceAtLeast(1)
            val desc = truncatePlain(entry.second, descMax)
            val pad = (innerWidth - 2 - keyCol.length - desc.length).coerceAtLeast(0)
            " ${style(cyan, keyCol, terminal)}$desc${" ".repeat(pad)} "
        }
        sb.append("\u001B[$row;${startCol}H")
            .append(style(cyan, "│", terminal))
            .append(line)
            .append(style(cyan, "│", terminal))
    }

    val closeHint = " Press ?, Esc, Enter, or q to close "
    val hintText = truncatePlain(closeHint, innerWidth)
    val hintPad = (innerWidth - hintText.length).coerceAtLeast(0)
    val hintRow = startRow + 1 + visibleEntries
    sb.append("\u001B[$hintRow;${startCol}H")
        .append(style(cyan, "│", terminal))
        .append(style(gray, "$hintText${" ".repeat(hintPad)}", terminal))
        .append(style(cyan, "│", terminal))

    val bottomRow = hintRow + 1
    sb.append("\u001B[$bottomRow;${startCol}H")
        .append(style(cyan, "╰${"─".repeat(innerWidth)}╯", terminal))
    return sb.toString()
}

internal fun paneTitle(title: String, active: Boolean, width: Int, terminal: Terminal): String {
    val dot = if (active) "● " else "  "
    val label = "$dot$title "
    val truncated = if (label.length >= width - 2) label.take((width - 2).coerceAtLeast(0)) else label
    val dashCount = (width - truncated.length - 2).coerceAtLeast(0)
    val bar = "┃$truncated┣${"━".repeat(dashCount)}"
    return if (active) style(cyan + bold, bar, terminal) else style(gray, bar, terminal)
}

internal fun kvLine(key: String, value: String, width: Int, terminal: Terminal): String {
    val k = "$key "
    val vWidth = (width - k.length).coerceAtLeast(1)
    val v = truncatePlain(value, vWidth)
    val pad = (width - k.length - v.length).coerceAtLeast(0)
    return "${style(gray, k, terminal)}$v${" ".repeat(pad)}"
}

internal fun style(terminal: Terminal, text: String, textStyle: (String) -> String): String =
    if (terminal.terminalInfo.ansiLevel == AnsiLevel.NONE) text else textStyle(text)

internal fun style(textStyle: TextStyle, text: String, terminal: Terminal): String =
    if (terminal.terminalInfo.ansiLevel == AnsiLevel.NONE) text else textStyle(text)

private fun commandText(layer: AnalyzedLayer): String = sanitizeForTerminal(layer.command, whitespaceAsSpace = true)

private fun platformText(analysis: DiveAnalysis): String =
    sanitizeForTerminal(platformText(analysis.os, analysis.architecture, analysis.variant))

internal fun padTruncate(text: String, width: Int): String = if (text.length >= width) text.take(width) else text.padEnd(width)

internal fun padAnsi(styledText: String, visibleLen: Int, width: Int): String =
    if (visibleLen >= width) styledText else styledText + " ".repeat(width - visibleLen)

internal fun truncatePlain(text: String, maxWidth: Int): String {
    if (maxWidth <= 0) return ""
    if (text.length <= maxWidth) return text
    return if (maxWidth <= 1) text.take(maxWidth) else text.take(maxWidth - 1) + "…"
}

internal fun wrapText(text: String, width: Int): List<String> {
    if (width <= 0) return listOf(text)
    if (text.length <= width) return listOf(text)
    val result = ArrayList<String>()
    var idx = 0
    while (idx < text.length) {
        val end = (idx + width).coerceAtMost(text.length)
        result += text.substring(idx, end)
        idx = end
    }
    return result
}
