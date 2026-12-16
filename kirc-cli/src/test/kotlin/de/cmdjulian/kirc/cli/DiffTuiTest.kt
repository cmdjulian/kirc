package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import de.cmdjulian.kirc.cli.service.DiffSide
import de.cmdjulian.kirc.cli.service.DiffType
import de.cmdjulian.kirc.cli.service.LayerReader
import de.cmdjulian.kirc.cli.service.compareImages
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.ArrayDeque

class DiffTuiTest {
    private val plain = Terminal(ansiLevel = AnsiLevel.NONE)

    private fun diff(a: TestImage = IMAGE_A, b: TestImage = IMAGE_B, types: Set<DiffType> = DiffType.ALL): ImageDiff = runBlocking {
        compareImages(side("a", a), side("b", b), types)
    }

    private fun side(name: String, image: TestImage): DiffSide {
        val (manifestBytes, configBytes, blobs) = encodeImage(image)
        val byDigest = blobs.associateBy { Digest.of(it) }
        val reader = LayerReader { layers, store ->
            layers.forEach { store(it.digest, readLayerTar(ByteArrayInputStream(byDigest.getValue(it.digest)), DiveLimits())) }
        }
        val descriptor = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifestBytes), manifestBytes.size.toLong())
        return DiffSide(name, descriptor, ImageManifest.parse(manifestBytes), ImageConfig.parse(configBytes), reader)
    }

    private fun DiffTuiState.paths(): List<String> = visibleRows().map { it.node.path }

    private fun DiffTuiState.press(vararg keys: DiveKey): Boolean = keys.all { handleKey(it, 10, 10) }

    private fun DiffTuiState.select(path: String) {
        fileIndex = visibleRows().indexOfFirst { it.node.path == path }
    }

    @Test
    fun `the explorer starts on the files with the changed directories expanded and unchanged paths hidden`() {
        val state = DiffTuiState(diff())
        state.focus shouldBe DiffPane.FILES
        val paths = state.paths()
        paths shouldContain "app/data"
        paths shouldContain "usr/share/doc"
        paths shouldContain "usr/bin/tool"
        paths shouldNotContain "app/keep.txt"
        paths shouldNotContain "etc/os-release"
        paths shouldNotContain "app/data/one"
    }

    @Test
    fun `the change toggles filter the tree`() {
        val state = DiffTuiState(diff())
        state.press(DiveKey.Char('u'))
        state.paths() shouldContain "app/keep.txt"
        state.press(DiveKey.Char('a'))
        state.paths() shouldNotContain "app/new.txt"
        state.press(DiveKey.Char('r'), DiveKey.Char('m'), DiveKey.Char('u'))
        state.paths() shouldBe emptyList()
        renderDiffFrame(state, 140, 30, plain) shouldContain "no paths match the filters"
        state.press(DiveKey.Char('a'), DiveKey.Char('r'), DiveKey.Char('m'))
        state.paths() shouldContain "usr/bin/link"
    }

    @Test
    fun `search, sort, expand and collapse change the rows`() {
        val state = DiffTuiState(diff())
        state.press(DiveKey.Char('/'), DiveKey.Char('o'), DiveKey.Char('n'), DiveKey.Char('e'), DiveKey.Backspace, DiveKey.Char('e'))
        state.filterQuery shouldBe "one"
        state.press(DiveKey.Enter)
        state.filterActive.shouldBeFalse()
        state.paths() shouldBe listOf("app", "app/data", "app/data/one")
        state.press(DiveKey.Escape)
        state.filterQuery shouldBe ""
        state.press(DiveKey.Char('/'), DiveKey.Space, DiveKey.Text("😀"), DiveKey.Escape)
        state.filterQuery shouldBe ""

        state.press(DiveKey.Char('c'))
        state.paths() shouldBe listOf("app", "etc", "usr")
        state.press(DiveKey.Char('e'))
        state.paths() shouldContain "app/data/two"
        state.press(DiveKey.Char('c'), DiveKey.Char('s'))
        state.sort shouldBe DiffSort.DELTA
        state.paths().first() shouldBe "app"

        state.select("app")
        state.press(DiveKey.Right)
        state.paths() shouldContain "app/new.txt"
        state.press(DiveKey.Down, DiveKey.Left)
        state.visibleRows()[state.fileIndex].node.path shouldBe "app"
        state.press(DiveKey.Left)
        state.paths() shouldNotContain "app/new.txt"
        state.press(DiveKey.Enter)
        state.paths() shouldContain "app/new.txt"
        state.press(DiveKey.Space)
        state.paths() shouldNotContain "app/new.txt"
    }

    @Test
    fun `navigation moves through both panes and q quits`() {
        val state = DiffTuiState(diff())
        state.press(DiveKey.End)
        state.fileIndex shouldBe state.visibleRows().size - 1
        state.press(DiveKey.Home, DiveKey.PageDown)
        state.fileIndex shouldBe 10.coerceAtMost(state.visibleRows().size - 1)
        state.press(DiveKey.PageUp, DiveKey.Char('j'), DiveKey.Char('k'))
        state.fileIndex shouldBe 0

        state.press(DiveKey.Tab)
        state.focus shouldBe DiffPane.SUMMARY
        state.press(DiveKey.Down, DiveKey.Down, DiveKey.End)
        state.summaryIndex shouldBe state.summaryLines.size - 1
        state.press(DiveKey.Up)
        state.summaryIndex shouldBe state.summaryLines.size - 2
        state.press(DiveKey.Enter)
        state.focus shouldBe DiffPane.FILES

        state.press(DiveKey.Char('?'))
        state.showHelp.shouldBeTrue()
        renderDiffFrame(state, 140, 40, plain) shouldContain "Keybindings"
        state.press(DiveKey.Char('x'), DiveKey.Escape)
        state.showHelp.shouldBeFalse()
        state.press(DiveKey.Char(']'), DiveKey.Char('['), DiveKey.Char('['))
        state.splitPercent shouldBe 39

        state.handleKey(DiveKey.Char('q'), 10, 10).shouldBeFalse()
        state.press(DiveKey.Char('/'))
        state.handleKey(DiveKey.CtrlC, 10, 10).shouldBeFalse()
        state.filterActive = false
        state.press(DiveKey.Char('?'))
        state.handleKey(DiveKey.CtrlC, 10, 10).shouldBeFalse()
    }

    @Test
    fun `the summary lists every section with markers`() {
        val lines = summaryLines(diff().report).map { it.text }
        lines[0] shouldStartWith "A a  linux/amd64"
        lines shouldContain "Metadata (4 changes)"
        lines shouldContain "~ user: root → app"
        lines shouldContain "+ env.NEW: 2"
        lines shouldContain "- env.OLD: 1"
        lines.any { it.startsWith("= A#1  B#1") }.shouldBeTrue()
        lines.any { it.startsWith("- A#2") && it.endsWith("COPY app") }.shouldBeTrue()
        lines shouldContain "+ USER app"
        lines shouldContain "  +4 added (11 B)"
        lines shouldContain "  1 with a new mtime only"
        summaryLines(diff(IMAGE_A, IMAGE_A).report).map { it.text } shouldContain "Identical: both are the same manifest"
    }

    @Test
    fun `frames render side by side, stacked, and without a file tree`() {
        val state = DiffTuiState(diff())
        state.select("usr/bin/tool")
        val wide = renderDiffFrame(state, 160, 40, plain)
        wide shouldContain "Summary"
        wide shouldContain "Files A → B [+-~·"
        wide shouldContain "Permission"
        wide shouldContain "(2 entries)"
        wide shouldContain "~ /usr/bin/tool size 7 B → 14 B"
        diffLayout(state, 160, 40).stacked.shouldBeFalse()

        val stacked = renderDiffFrame(state, 80, 30, plain)
        stacked shouldContain "Tab: Pane"
        diffLayout(state, 80, 30).stacked.shouldBeTrue()
        state.press(DiveKey.Char('/'))
        renderDiffFrame(state, 80, 30, plain) shouldContain "Search: _"

        val colored = renderDiffFrame(DiffTuiState(diff()), 160, 40, Terminal(ansiLevel = AnsiLevel.TRUECOLOR))
        colored shouldContain "\u001B["

        val metadataOnly = DiffTuiState(diff(types = DiffType.WITHOUT_LAYERS))
        metadataOnly.focus shouldBe DiffPane.SUMMARY
        renderDiffFrame(metadataOnly, 120, 30, plain) shouldContain "Files were not compared"
        metadataOnly.press(DiveKey.Tab, DiveKey.Char('/'))
        metadataOnly.focus shouldBe DiffPane.SUMMARY
        renderDiffFrame(DiffTuiState(diff(IMAGE_A, IMAGE_A)), 120, 30, plain) shouldContain "identical"
    }

    @Test
    fun `the detail line names what changed`() {
        val root = diff().fileTree!!
        nodeDetail(findNode(root, "app/data")!!) shouldBe "+ /app/data/ added: dir, 3 B, 2 entries, drwxr-xr-x 0:0"
        nodeDetail(findNode(root, "app/old.txt")!!) shouldBe "- /app/old.txt removed: file, 3 B, -rw-r--r-- 0:0"
        nodeDetail(findNode(root, "etc/passwd")!!) shouldBe "~ /etc/passwd mode -rw-r--r-- → -rw-------"
        nodeDetail(findNode(root, "usr/bin/link")!!) shouldBe "~ /usr/bin/link link tool → other"
        nodeDetail(findNode(root, "app")!!) shouldStartWith "~ /app/ contents changed, "
        nodeDetail(findNode(root, "app/keep.txt")!!) shouldBe "  /app/keep.txt unchanged: file, 4 B (new mtime only)"
        signedBytes(0) shouldBe "±0 B"
        signedBytes(-2048) shouldBe "-2.0 KiB"
    }

    @Test
    fun `the explore loop draws the diff and ends with the input`(): Unit = runBlocking {
        val keys = object : DiveTui.KeySource {
            val queue = ArrayDeque(listOf<DiveTui.Polled>(DiveTui.Polled.Key(DiveKey.Down), DiveTui.Polled.Nothing, DiveTui.Polled.Eof))

            override fun poll(): DiveTui.Polled = queue.poll() ?: DiveTui.Polled.Eof

            override fun size(): Pair<Int, Int> = 120 to 30

            override fun close() = Unit
        }
        val output = ByteArrayOutputStream()
        val state = DiffTuiState(diff())
        val screen = DiveTui.DiveScreen(PrintStream(output, true, Charsets.UTF_8), keys)
        DiveTui.explore(DiffView(state), keys, screen, plain)
        state.fileIndex shouldBe 1
        output.toString(Charsets.UTF_8) shouldContain "Files A → B"
        DiffView(state).handleKey(DiveKey.Char('q'), 120, 30).shouldBeFalse()
    }

    @Test
    fun `the explorer refuses to start when stdout is not a terminal`(): Unit = runBlocking {
        val error = shouldThrow<CliExecutionError> {
            DiveTui.runView(DiffView(DiffTuiState(diff())), "diff", "--plain or --json", stdoutIsTerminal = { false })
        }
        error.message shouldContain "kirc diff"
        error.message shouldContain "--plain or --json"
    }
}
