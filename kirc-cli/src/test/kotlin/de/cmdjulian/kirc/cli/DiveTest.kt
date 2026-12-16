package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.doubles.shouldBeBetween
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Duration

class DiveTest {
    @Test
    fun `interactive dive refuses to start when stdout is not a terminal`(): Unit = runBlocking {
        val analysis = buildDiveAnalysis("example/app:1.0", "sha256:root", "amd64", "linux", emptyList())
        val error = shouldThrow<CliExecutionError> { DiveTui.run(analysis, stdoutIsTerminal = { false }) }
        error.message shouldContain "stdout is not a terminal"
        error.message shouldContain "--ci or --json"
    }

    @Test
    fun `isStdoutTerminal is false when stdout is captured by the test runner`() {
        DiveTui.isStdoutTerminal() shouldBe false
    }

    @Test
    fun `normalizeTarPath and formatUnixMode handle tar paths and POSIX modes`() {
        normalizeTarPath("./app/bin/run") shouldBe "app/bin/run"
        normalizeTarPath("/etc/") shouldBe "etc"
        normalizeTarPath(".") shouldBe null
        normalizeTarPath("") shouldBe null

        formatUnixMode(0b111_101_101, isDir = true, isSymlink = false) shouldBe "drwxr-xr-x"
        formatUnixMode(0b110_100_100, isDir = false, isSymlink = false) shouldBe "-rw-r--r--"
        formatUnixMode(0b111_111_111, isDir = false, isSymlink = true) shouldBe "lrwxrwxrwx"
    }

    @Test
    fun `normalizeTarPath keeps backslashes as ordinary filename characters`() {
        normalizeTarPath("lib/systemd/system/system-systemd\\x2dcryptsetup.slice") shouldBe
            "lib/systemd/system/system-systemd\\x2dcryptsetup.slice"
        normalizeTarPath("./etc/.wh.a\\x2db.mount") shouldBe "etc/.wh.a\\x2db.mount"
    }

    @Test
    fun `readTarEntries parses files, directories, and symlinks`() {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tar ->
            val dir = TarArchiveEntry("app/")
            dir.mode = 0b111_101_101
            tar.putArchiveEntry(dir)
            tar.closeArchiveEntry()

            val payload = "hello".encodeToByteArray()
            val file = TarArchiveEntry("./app/hello.txt")
            file.size = payload.size.toLong()
            file.mode = 0b110_100_100
            file.userId = 1000
            file.groupId = 1000
            tar.putArchiveEntry(file)
            tar.write(payload)
            tar.closeArchiveEntry()

            val link = TarArchiveEntry("app/current", TarArchiveEntry.LF_SYMLINK)
            link.linkName = "hello.txt"
            tar.putArchiveEntry(link)
            tar.closeArchiveEntry()
        }

        val entries = readTarEntries(ByteArrayInputStream(baos.toByteArray()))
        entries.size shouldBe 3
        entries[0].path shouldBe "app"
        entries[0].isDir shouldBe true
        entries[1].path shouldBe "app/hello.txt"
        entries[1].size shouldBe 5L
        entries[1].uid shouldBe 1000L
        entries[2].isSymlink shouldBe true
        entries[2].linkName shouldBe "hello.txt"
    }

    @Test
    fun `buildDiveAnalysis tracks diffs, whiteouts, opaque whiteouts, and wasted space`() {
        val layer0 = LayerInput(
            index = 0,
            digest = "sha256:" + "a".repeat(64),
            sizeBytes = 100L,
            command = "ADD base",
            entries = listOf(
                TarFileEntry("etc", "etc", isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0),
                TarFileEntry("etc/conf", "conf", isDir = false, size = 100L, mode = 0b110_100_100, uid = 0, gid = 0),
                TarFileEntry("tmp", "tmp", isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0),
                TarFileEntry("tmp/cache.bin", "cache.bin", isDir = false, size = 300L, mode = 0b110_100_100, uid = 0, gid = 0),
                TarFileEntry("var", "var", isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0),
                TarFileEntry("var/a.txt", "a.txt", isDir = false, size = 50L, mode = 0b110_100_100, uid = 0, gid = 0),
            ),
        )
        val layer1 = LayerInput(
            index = 1,
            digest = "sha256:" + "b".repeat(64),
            sizeBytes = 200L,
            command = "RUN update",
            entries = listOf(
                // Overwrite etc/conf (100 bytes wasted)
                TarFileEntry("etc/conf", "conf", isDir = false, size = 120L, mode = 0b110_100_100, uid = 0, gid = 0),
                // Whiteout tmp/cache.bin (300 bytes wasted)
                TarFileEntry("tmp/.wh.cache.bin", ".wh.cache.bin", isDir = false, size = 0L, mode = 0b110_100_100, uid = 0, gid = 0),
                // Opaque whiteout in var (50 bytes wasted)
                TarFileEntry("var/.wh..wh..opq", ".wh..wh..opq", isDir = false, size = 0L, mode = 0b110_100_100, uid = 0, gid = 0),
                TarFileEntry("var/b.txt", "b.txt", isDir = false, size = 80L, mode = 0b110_100_100, uid = 0, gid = 0),
            ),
        )

        val analysis = buildDiveAnalysis("alpine:test", "sha256:root", "amd64", "linux", listOf(layer0, layer1))

        // totalLayerBytes = 100 + 300 + 50 + 120 + 80 = 650
        // wastedBytes = 100 + 300 + 50 = 450
        // final totalSizeBytes = 120 + 80 = 200
        analysis.totalLayerBytes shouldBe 650L
        analysis.wastedBytes shouldBe 450L
        analysis.totalSizeBytes shouldBe 200L
        analysis.efficiencyPercent.shouldBeBetween(30.7, 30.8, 0.01)

        analysis.wastedPaths.first().path shouldBe "/tmp/cache.bin"
        analysis.wastedPaths.first().wastedBytes shouldBe 300L

        val l1 = analysis.layers[1]
        l1.addedCount shouldBe 1
        l1.modifiedCount shouldBe 1
        l1.removedCount shouldBe 2
        l1.tree.children["etc"]?.children?.get("conf")?.change shouldBe ChangeType.MODIFIED
        l1.tree.children["tmp"]?.children?.get("cache.bin")?.change shouldBe ChangeType.REMOVED
        l1.tree.children["var"]?.children?.get("a.txt")?.change shouldBe ChangeType.REMOVED
        l1.tree.children["var"]?.children?.get("b.txt")?.change shouldBe ChangeType.ADDED
        l1.tree.size shouldBe 200L

        // a layer's size is the uncompressed size of its files, as dive shows it; the blob size is separate
        analysis.layers.map { it.sizeBytes } shouldBe listOf(450L, 200L)
        analysis.layers.map { it.compressedSizeBytes } shouldBe listOf(100L, 200L)
        analysis.layers.sumOf { it.sizeBytes } shouldBe analysis.totalLayerBytes
        val json = analysis.toJsonOutput()
        json.compressedSizeBytes shouldBe 300L
        json.layers.map { it.sizeBytes to it.compressedSizeBytes } shouldBe listOf(450L to 100L, 200L to 200L)
    }

    @Test
    fun `buildDiveAnalysis drops lower directory tree replaced by a symlink or file without whiteouts`() {
        val dirMode = 0b111_101_101
        val fileMode = 0b110_100_100
        val layer0 = LayerInput(
            index = 0,
            digest = "sha256:" + "c".repeat(64),
            sizeBytes = 600L,
            command = "ADD app",
            entries = listOf(
                TarFileEntry("opt", "opt", isDir = true, size = 0L, mode = dirMode, uid = 0, gid = 0),
                TarFileEntry("opt/app", "app", isDir = true, size = 0L, mode = dirMode, uid = 0, gid = 0),
                TarFileEntry("opt/app/lib", "lib", isDir = true, size = 0L, mode = dirMode, uid = 0, gid = 0),
                TarFileEntry("opt/app/lib/big.jar", "big.jar", isDir = false, size = 500L, mode = fileMode, uid = 0, gid = 0),
                TarFileEntry("foo", "foo", isDir = false, size = 100L, mode = fileMode, uid = 0, gid = 0),
            ),
        )
        val layer1 = LayerInput(
            index = 1,
            digest = "sha256:" + "d".repeat(64),
            sizeBytes = 10L,
            command = "RUN rm -rf /opt/app && ln -s /srv/app /opt/app && rm foo && mkdir foo && touch foo/bar",
            entries = listOf(
                // overlay2 emits only the symlink, no whiteouts for opt/app/**
                TarFileEntry(
                    "opt/app",
                    "app",
                    isDir = false,
                    size = 0L,
                    mode = 0b111_111_111,
                    uid = 0,
                    gid = 0,
                    isSymlink = true,
                    linkName = "/srv/app",
                ),
                // implicit parent: foo/bar with no foo/ entry replaces the regular file foo
                TarFileEntry("foo/bar", "bar", isDir = false, size = 10L, mode = fileMode, uid = 0, gid = 0),
            ),
        )

        val analysis = buildDiveAnalysis("example/app:1.0", "sha256:root", "amd64", "linux", listOf(layer0, layer1))

        analysis.totalLayerBytes shouldBe 610L
        analysis.totalSizeBytes shouldBe 10L
        analysis.wastedBytes shouldBe 600L

        val l1 = analysis.layers[1]
        val app = l1.tree.children["opt"]?.children?.get("app")
        app?.isSymlink shouldBe true
        app?.children?.values?.filter { it.change != ChangeType.REMOVED } shouldBe emptyList()
        l1.removedCount shouldBe 3
        l1.tree.children["foo"]?.isDir shouldBe true
        l1.tree.children["foo"]?.children?.get("bar")?.change shouldBe ChangeType.ADDED
        l1.tree.size shouldBe 10L
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `buildDiveAnalysis does not materialize a full snapshot tree per repeated empty layer`() {
        // One layer with 100k files followed by 1,000 repeats of the empty layer, as in old Docker or
        // schema-1-converted images. Building one cumulative tree per layer up front would need ~10^8 tree
        // nodes and run out of memory long before finishing.
        val fileCount = 100_000
        val emptyLayers = 1_000
        val files = ArrayList<TarFileEntry>(fileCount)
        for (i in 0 until fileCount) {
            files += TarFileEntry("d${i / 1_000}/f$i", "f$i", isDir = false, size = 0L, mode = 0b110_100_100, uid = 0, gid = 0)
        }
        val emptyDigest = "sha256:a3ed95caeb02ffe68cdd9fd84406680ae93d633cb16422d00e8a7c22955b46d4"
        val layers = listOf(LayerInput(0, "sha256:" + "f".repeat(64), 1L, "ADD files", files)) +
            (1..emptyLayers).map { LayerInput(it, emptyDigest, 32L, "(empty)", emptyList()) }

        val analysis = buildDiveAnalysis("big:test", "sha256:root", "amd64", "linux", layers)

        analysis.layers.size shouldBe emptyLayers + 1
        analysis.layers[0].addedCount shouldBe fileCount
        analysis.layers.last().addedCount shouldBe 0
        val last = analysis.layers.last().tree
        last.children.size shouldBe fileCount / 1_000
        last.children["d7"]?.children?.get("f7000")?.change shouldBe ChangeType.UNCHANGED
        analysis.layers[0].tree.children["d7"]?.children?.get("f7000")?.change shouldBe ChangeType.ADDED
        // Going back and forth again yields the same per-layer view
        analysis.layers.last().tree.children["d7"]?.children?.get("f7000")?.change shouldBe ChangeType.UNCHANGED
    }

    @Test
    fun `dive rejects images with more entries than the limit`() {
        val entries = (0 until 3).map { TarFileEntry("f$it", "f$it", isDir = false, size = 1L, mode = 0b110_100_100, uid = 0, gid = 0) }
        val layers = listOf(LayerInput(0, "sha256:" + "a".repeat(64), 1L, "ADD", entries))
        shouldThrow<DiveLimitExceededException> {
            buildDiveAnalysis("x", "sha256:root", "amd64", "linux", layers, maxEntries = 2)
        }.message shouldContain "more than the 2"

        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tar ->
            for (i in 0 until 3) {
                tar.putArchiveEntry(TarArchiveEntry("f$i"))
                tar.closeArchiveEntry()
            }
        }
        shouldThrow<DiveLimitExceededException> {
            readTarEntries(ByteArrayInputStream(baos.toByteArray()), maxEntries = 2)
        }.message shouldContain "more than 2"
        readTarEntries(ByteArrayInputStream(baos.toByteArray()), maxEntries = 3).size shouldBe 3
        // the per-layer cap follows a raised --max-entries budget instead of a fixed constant
        readTarEntries(ByteArrayInputStream(baos.toByteArray()), DiveLimits(maxEntries = 3)).size shouldBe 3
        shouldThrow<DiveLimitExceededException> {
            readTarEntries(ByteArrayInputStream(baos.toByteArray()), DiveLimits(maxEntries = 2))
        }.message shouldContain "--max-entries"
    }

    @Test
    fun `buildDiveAnalysis does not mark re-listed unchanged parent directories as modified`() {
        fun dir(path: String, mode: Int = 0b111_101_101, uid: Long = 0) =
            TarFileEntry(path, path.substringAfterLast('/'), isDir = true, size = 0L, mode = mode, uid = uid, gid = 0)
        val layer0 = LayerInput(
            index = 0,
            digest = "sha256:" + "a".repeat(64),
            sizeBytes = 10L,
            command = "ADD base",
            entries = listOf(dir("usr"), dir("usr/local"), dir("usr/local/bin"), dir("opt")),
        )
        val layer1 = LayerInput(
            index = 1,
            digest = "sha256:" + "b".repeat(64),
            sizeBytes = 20L,
            command = "COPY app /usr/local/bin/app",
            entries = listOf(
                dir("usr"),
                dir("usr/local"),
                dir("usr/local/bin"),
                TarFileEntry("usr/local/bin/app", "app", isDir = false, size = 5L, mode = 0b111_101_101, uid = 0, gid = 0),
                // Ownership change on an existing directory is a real modification
                dir("opt", uid = 1000),
            ),
        )

        val analysis = buildDiveAnalysis("app:test", "sha256:root", "amd64", "linux", listOf(layer0, layer1))

        val l1 = analysis.layers[1]
        l1.addedCount shouldBe 1
        l1.modifiedCount shouldBe 1
        l1.tree.children["usr"]?.change shouldBe ChangeType.UNCHANGED
        l1.tree.children["usr"]?.children?.get("local")?.change shouldBe ChangeType.UNCHANGED
        l1.tree.children["opt"]?.change shouldBe ChangeType.MODIFIED
        analysis.toJsonOutput().layers[1].modified shouldBe 1
    }

    @Test
    fun `DiveState navigates layers, expands directories, filters, and renders`() {
        val l0 = LayerInput(
            index = 0,
            digest = "sha256:" + "1".repeat(64),
            sizeBytes = 100L,
            command = "FROM scratch",
            entries = listOf(
                TarFileEntry("app", "app", isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0),
                TarFileEntry("app/app.jar", "app.jar", isDir = false, size = 100L, mode = 0b110_100_100, uid = 0, gid = 0),
                TarFileEntry("etc", "etc", isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0),
                TarFileEntry("etc/hosts", "hosts", isDir = false, size = 20L, mode = 0b110_100_100, uid = 0, gid = 0),
            ),
        )
        val l1 = LayerInput(
            index = 1,
            digest = "sha256:" + "2".repeat(64),
            sizeBytes = 50L,
            command = "COPY extra.txt /app/",
            entries = listOf(
                TarFileEntry("app/extra.txt", "extra.txt", isDir = false, size = 50L, mode = 0b110_100_100, uid = 0, gid = 0),
            ),
        )
        val analysis = buildDiveAnalysis("example/app:1.0", "sha256:root", "amd64", "linux", listOf(l0, l1))
        val state = DiveState(analysis)

        state.selectedLayerIndex shouldBe 1
        state.focus shouldBe FocusPane.LAYERS
        state.handleKey(DiveKey.Up) shouldBe true
        state.selectedLayerIndex shouldBe 0
        state.handleKey(DiveKey.Down) shouldBe true
        state.selectedLayerIndex shouldBe 1

        // Switch to FILES: "app" is auto-expanded because extra.txt was added in layer 1
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.FILES
        state.visibleRows().map { it.node.name } shouldBe listOf("app", "app.jar", "extra.txt", "etc")
        // Collapse "app" with Enter, then expand again
        state.handleKey(DiveKey.Enter) shouldBe true
        state.visibleRows().map { it.node.name } shouldBe listOf("app", "etc")
        state.handleKey(DiveKey.Enter) shouldBe true
        state.visibleRows().map { it.node.name } shouldBe listOf("app", "app.jar", "extra.txt", "etc")

        // Collapse all ('c') and expand all ('e')
        state.handleKey(DiveKey.Char('c')) shouldBe true
        state.visibleRows().map { it.node.name } shouldBe listOf("app", "etc")
        state.handleKey(DiveKey.Char('e')) shouldBe true
        state.visibleRows().map { it.node.name } shouldBe listOf("app", "app.jar", "extra.txt", "etc", "hosts")

        // Toggle Layer Changes view (only app and extra.txt remain)
        state.handleKey(DiveKey.Char('a')) shouldBe true
        state.viewMode shouldBe TreeViewMode.LAYER_CHANGES
        state.visibleRows().map { it.node.name } shouldBe listOf("app", "extra.txt")

        // Filter
        state.handleKey(DiveKey.Char('/')) shouldBe true
        state.filterActive shouldBe true
        state.handleKey(DiveKey.Char('x')) shouldBe true
        state.handleKey(DiveKey.Backspace) shouldBe true
        state.handleKey(DiveKey.Char('e')) shouldBe true
        state.handleKey(DiveKey.Enter) shouldBe true
        state.filterActive shouldBe false
        state.filterQuery shouldBe "e"

        val frame = renderFrame(state, 120, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        frame shouldContain "Layers"
        frame shouldContain "Layer Details"
        frame shouldContain "Image Details"
        frame shouldContain "Current Layer Contents"
        frame shouldContain "example/app:1.0"

        val narrowFrame = renderFrame(state, 90, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        narrowFrame shouldContain "Layers"
        narrowFrame shouldContain "Details (d: full)"
        narrowFrame shouldContain "Current Layer Contents"
        narrowFrame shouldContain "example/app:1.0"

        state.handleKey(DiveKey.Char('d')) shouldBe true
        val fullDetailsNarrow = renderFrame(state, 90, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        fullDetailsNarrow shouldContain "Layer Details"
        fullDetailsNarrow shouldContain "Image Details"
        fullDetailsNarrow shouldContain "Layer Size Distribution:"
        state.handleKey(DiveKey.Char('d')) shouldBe true

        state.handleKey(DiveKey.Char('?')) shouldBe true
        state.showHelpPopup shouldBe true
        val helpFrame = renderFrame(state, 120, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        helpFrame shouldContain "Keybindings"
        helpFrame shouldContain "Move split divider left / right"
        state.handleKey(DiveKey.Escape) shouldBe true
        state.showHelpPopup shouldBe false

        // Pressing ']' repeatedly locks at the max split so a single '[' immediately shrinks it
        repeat(10) { state.handleKey(DiveKey.Char(']')) shouldBe true }
        val atMax = state.splitPercent!!
        state.handleKey(DiveKey.Char('[')) shouldBe true
        (state.splitPercent!! < atMax) shouldBe true

        state.handleKey(DiveKey.Char('q')) shouldBe false
    }

    @Test
    fun `the frame takes the real terminal size, also below 80x24, and 80x24 only when the size is unknown`() {
        DiveTui.frameSize(70, 20) shouldBe (70 to 20)
        DiveTui.frameSize(200, 60) shouldBe (200 to 60)
        DiveTui.frameSize(0, 0) shouldBe (80 to 24)
        DiveTui.frameSize(-1, 30) shouldBe (80 to 24)

        // renderFrame applies its own floor of 50x16 and addresses no row below the real terminal
        val state = DiveState(buildDiveAnalysis("example/app:1.0", "sha256:cfg", "amd64", "linux", emptyList()))
        val frame = renderFrame(state, 70, 20, Terminal(ansiLevel = AnsiLevel.NONE))
        Regex("\u001B\\[(\\d+);1H").findAll(frame).map { it.groupValues[1].toInt() }.max() shouldBe 20
    }

    @Test
    fun `renderFrame does not crash on wide terminals with few rows`() {
        val layer = LayerInput(
            index = 0,
            digest = "sha256:" + "1".repeat(64),
            sizeBytes = 20L,
            command = "FROM scratch",
            entries = listOf(
                TarFileEntry("etc", "etc", isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0),
                TarFileEntry("etc/hosts", "hosts", isDir = false, size = 20L, mode = 0b110_100_100, uid = 0, gid = 0),
            ),
        )
        val state = DiveState(buildDiveAnalysis("example/app:1.0", "sha256:cfg", "amd64", "linux", listOf(layer)))
        val terminal = Terminal(ansiLevel = AnsiLevel.NONE)
        for (width in 110..200 step 10) {
            for (height in 1..20) {
                val frame = renderFrame(state, width, height, terminal)
                frame shouldContain "Layers"
                frame shouldContain "Current Layer Contents"
            }
        }
    }

    @Test
    fun `readKey parses ANSI escape sequences and control characters`() {
        val bytes = byteArrayOf(
            27, '['.code.toByte(), 'A'.code.toByte(),
            27, '['.code.toByte(), 'B'.code.toByte(),
            27, '['.code.toByte(), '5'.code.toByte(), '~'.code.toByte(),
            9,
            13,
            3,
        )
        val input = ByteArrayInputStream(bytes)
        readKey(input) shouldBe DiveKey.Up
        readKey(input) shouldBe DiveKey.Down
        readKey(input) shouldBe DiveKey.PageUp
        readKey(input) shouldBe DiveKey.Tab
        readKey(input) shouldBe DiveKey.Enter
        readKey(input) shouldBe DiveKey.CtrlC
        readKey(input) shouldBe null
    }

    @Test
    fun `readKey ignores unknown escape sequences and alt combinations instead of turning them into Escape`() {
        val input = ByteArrayInputStream(
            (
                "\u001B[1;5A" + // Ctrl+Up: an arrow key, like the Mordant key source maps it
                    "\u001B[3~" + // Delete
                    "\u001BOP" + // F1
                    "\u001B[1;2C" + // Shift+Right
                    "\u001B[5;5~" + // Ctrl+PageUp
                    "\u001Bb" + // Alt+b
                    "q" +
                    "\u001B" // a lone Escape
                ).encodeToByteArray(),
        )
        readKey(input) shouldBe DiveKey.Up
        readKey(input) shouldBe DiveKey.Right
        readKey(input) shouldBe DiveKey.PageUp
        readKey(input) shouldBe DiveKey.Char('q')
        readKey(input) shouldBe DiveKey.Escape
        readKey(input) shouldBe null
    }

    @Test
    fun `untrusted names, link targets, commands, and platform never reach the terminal as control characters`() {
        val evil = "x\u001b]52;c;cHduZWQ=\u0007\r\n::error::pwned\u009b2J"
        val l0 = LayerInput(
            index = 0,
            digest = "sha256:" + "1".repeat(64),
            sizeBytes = 1L,
            command = "RUN <<EOF\necho \u001b[2J\nEOF",
            entries = listOf(
                TarFileEntry(evil, evil, isDir = false, size = 1L, mode = 0b110_100_100, uid = 0, gid = 0),
                TarFileEntry(
                    "link",
                    "link",
                    isDir = false,
                    size = 0L,
                    mode = 0b111_111_111,
                    uid = 0,
                    gid = 0,
                    isSymlink = true,
                    linkName = "\u001b]0;title\u0007",
                ),
            ),
        )
        val l1 = LayerInput(
            index = 1,
            digest = "sha256:" + "2".repeat(64),
            sizeBytes = 0L,
            command = "RUN rm\u0007",
            entries = listOf(TarFileEntry(".wh.$evil", ".wh.$evil", isDir = false, size = 0L, mode = 0, uid = 0, gid = 0)),
        )
        val analysis = buildDiveAnalysis("evil/img", "sha256:root", "amd64\n::add-mask::x", "linux\u001b[2J", listOf(l0, l1))
        // The raw name stays the internal key, so diffing still works.
        analysis.wastedPaths.single().path shouldBe "/$evil"

        val cursorControl = Regex("\u001B\\[[0-9;]*[HK]")
        fun assertNoControls(text: String) {
            val bad = cursorControl.replace(text, "").filter { it.code < 0x20 || it.code in 0x7F..0x9F }
            bad shouldBe ""
        }

        val state = DiveState(analysis)
        for (width in listOf(140, 90)) {
            for (layer in listOf(0, 1)) {
                state.selectedLayerIndex = layer
                state.focus = FocusPane.FILES
                for (file in 0..1) {
                    state.selectedFileIndex = file
                    assertNoControls(renderFrame(state, width, 30, Terminal(ansiLevel = AnsiLevel.NONE)))
                    state.handleKey(DiveKey.Char('d'))
                    assertNoControls(renderFrame(state, width, 30, Terminal(ansiLevel = AnsiLevel.NONE)))
                    state.handleKey(DiveKey.Char('d'))
                }
            }
        }
        state.selectedLayerIndex = 0
        renderFrame(state, 140, 30, Terminal(ansiLevel = AnsiLevel.NONE)) shouldContain "x\\x1b]52;c;cHduZWQ=\\x07"

        val ci = ciSummaryLines(analysis)
        ci.forEach { assertNoControls(it) }
        ci.joinToString("\n") shouldContain "linux\\x1b[2J/amd64\\x0a::add-mask::x"
    }

    @Test
    fun `buildDiveAnalysis handles many whiteouts over many files without quadratic scans`() {
        val fileCount = 60_000
        val dirs = (0 until 60).map { d -> TarFileEntry("d$d", "d$d", isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0) }
        val files = (0 until fileCount).map { i ->
            TarFileEntry("d${i % 60}/f$i", "f$i", isDir = false, size = 1L, mode = 0b110_100_100, uid = 0, gid = 0)
        }
        val base = LayerInput(index = 0, digest = "sha256:" + "a".repeat(64), sizeBytes = 1L, command = "ADD base", entries = dirs + files)
        // Whiteout every file individually, plus opaque markers on half of the directories.
        val whiteouts = (0 until fileCount).map { i ->
            TarFileEntry("d${i % 60}/.wh.f$i", ".wh.f$i", isDir = false, size = 0L, mode = 0b110_100_100, uid = 0, gid = 0)
        }
        val opaque = (0 until 30).map { d ->
            TarFileEntry("d$d/.wh..wh..opq", ".wh..wh..opq", isDir = false, size = 0L, mode = 0b110_100_100, uid = 0, gid = 0)
        }
        val purge =
            LayerInput(index = 1, digest = "sha256:" + "b".repeat(64), sizeBytes = 1L, command = "RUN rm", entries = opaque + whiteouts)

        val analysis = assertTimeoutPreemptively<DiveAnalysis>(Duration.ofSeconds(10)) {
            buildDiveAnalysis("big:test", "sha256:root", "amd64", "linux", listOf(base, purge))
        }

        analysis.layers[1].removedCount shouldBe fileCount
        analysis.totalSizeBytes shouldBe 0L
        analysis.wastedBytes shouldBe fileCount.toLong()
        analysis.layers[1].tree.children["d0"]?.children?.get("f0")?.change shouldBe ChangeType.REMOVED
        analysis.layers[1].tree.children["d59"]?.change shouldBe ChangeType.UNCHANGED
    }

    @Test
    fun `buildDiveAnalysis whiteout removes only the exact path and its subtree`() {
        fun dir(p: String) = TarFileEntry(p, p.substringAfterLast('/'), isDir = true, size = 0L, mode = 0b111_101_101, uid = 0, gid = 0)
        fun file(p: String) = TarFileEntry(p, p.substringAfterLast('/'), isDir = false, size = 10L, mode = 0b110_100_100, uid = 0, gid = 0)
        val base = LayerInput(
            index = 0,
            digest = "sha256:" + "a".repeat(64),
            sizeBytes = 1L,
            command = "ADD base",
            entries = listOf(dir("a"), file("a/x"), dir("a/sub"), file("a/sub/y"), file("a-b"), dir("a0"), file("a0/z"), file("ab")),
        )
        val rm = LayerInput(
            index = 1,
            digest = "sha256:" + "b".repeat(64),
            sizeBytes = 1L,
            command = "RUN rm -r a",
            entries = listOf(file(".wh.a")),
        )

        val analysis = buildDiveAnalysis("t", "sha256:root", "amd64", "linux", listOf(base, rm))

        analysis.layers[1].removedCount shouldBe 4
        analysis.totalSizeBytes shouldBe 30L
        val root = analysis.layers[1].tree
        root.children["a"]?.change shouldBe ChangeType.REMOVED
        root.children["a-b"]?.change shouldBe ChangeType.UNCHANGED
        root.children["a0"]?.children?.get("z")?.change shouldBe ChangeType.UNCHANGED
        root.children["ab"]?.change shouldBe ChangeType.UNCHANGED
    }

    @Test
    fun `readTarEntries enforces a shared entry budget and a path length cap`() {
        fun tarOf(vararg names: String): ByteArray {
            val baos = ByteArrayOutputStream()
            TarArchiveOutputStream(baos).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for (name in names) {
                    tar.putArchiveEntry(TarArchiveEntry(name))
                    tar.closeArchiveEntry()
                }
            }
            return baos.toByteArray()
        }

        val limits = DiveLimits(maxEntries = 3, maxPathLength = 64)
        readTarEntries(ByteArrayInputStream(tarOf("a", "b")), limits).size shouldBe 2
        val tooMany = shouldThrow<DiveLimitExceededException> {
            readTarEntries(ByteArrayInputStream(tarOf("c", "d")), limits)
        }
        tooMany.message shouldContain "--max-entries"

        val tooLong = shouldThrow<DiveLimitExceededException> {
            readTarEntries(ByteArrayInputStream(tarOf("x/".repeat(40) + "f")), DiveLimits(maxEntries = 10, maxPathLength = 64))
        }
        tooLong.message shouldContain "--max-path-length"
    }

    @Test
    fun `readKey decodes UTF-8 and skips unmapped control bytes`() {
        val bytes =
            byteArrayOf(2, 26, 28) + "ü€".toByteArray(Charsets.UTF_8) + "\uD83D\uDE00".toByteArray(Charsets.UTF_8) +
                byteArrayOf('a'.code.toByte())
        val input = ByteArrayInputStream(bytes)
        readKey(input) shouldBe DiveKey.Char('ü')
        readKey(input) shouldBe DiveKey.Char('€')
        readKey(input) shouldBe DiveKey.Text("\uD83D\uDE00")
        readKey(input) shouldBe DiveKey.Char('a')
        readKey(input) shouldBe null
    }

    @Test
    fun `filter only accepts printable characters and backspace removes whole code points`() {
        val l0 = LayerInput(
            index = 0,
            digest = "sha256:" + "1".repeat(64),
            sizeBytes = 10L,
            command = "FROM scratch",
            entries = listOf(TarFileEntry("a", "a", isDir = false, size = 10L, mode = 0b110_100_100, uid = 0, gid = 0)),
        )
        val state = DiveState(buildDiveAnalysis("example/app:1.0", "sha256:root", "amd64", "linux", listOf(l0)))
        state.handleKey(DiveKey.Char('/'))
        state.handleKey(DiveKey.Char('\u001A'))
        state.handleKey(DiveKey.Char('ü'))
        state.handleKey(DiveKey.Text("\uD83D\uDE00"))
        state.filterQuery shouldBe "ü\uD83D\uDE00"
        state.handleKey(DiveKey.Backspace)
        state.filterQuery shouldBe "ü"
    }

    @Test
    fun `files pane shows long uid and gid values in full and in the selected-file footer`() {
        val layer = LayerInput(
            index = 0,
            digest = "sha256:" + "3".repeat(64),
            sizeBytes = 30L,
            command = "COPY . /",
            entries = listOf(
                TarFileEntry("remap.txt", "remap.txt", isDir = false, size = 10L, mode = 0b110_100_100, uid = 100000, gid = 100000),
                TarFileEntry("shift.txt", "shift.txt", isDir = false, size = 20L, mode = 0b110_100_100, uid = 1000680000, gid = 0),
                TarFileEntry("zz.txt", "zz.txt", isDir = false, size = 0L, mode = 0b110_100_100, uid = Long.MAX_VALUE, gid = 10L),
            ),
        )
        val state = DiveState(buildDiveAnalysis("example/ids:1.0", "sha256:root", "amd64", "linux", listOf(layer)))
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.FILES
        state.visibleRows().first().node.name shouldBe "remap.txt"

        val frame = renderFrame(state, 160, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        frame shouldContain "100000:100000"
        frame shouldContain "1000680000:0 "
        frame shouldContain "uid:gid 100000:100000"
        // Ids that cannot fit even the widened column are visibly cut, never silently shortened
        frame shouldContain "9223372036854775807:… "
    }

    @Test
    fun `side-by-side left column shrinks layers pane to fit and separates sections with blank lines`() {
        val l0 = LayerInput(
            index = 0,
            digest = "sha256:" + "a".repeat(64),
            sizeBytes = 500L,
            command = "RUN echo " + "x".repeat(120),
            entries = listOf(TarFileEntry("tmp/dup.bin", "dup.bin", isDir = false, size = 500L, mode = 0b110_100_100, uid = 0, gid = 0)),
        )
        val l1 = LayerInput(
            index = 1,
            digest = "sha256:" + "b".repeat(64),
            sizeBytes = 500L,
            command = "RUN overwrite",
            entries = listOf(TarFileEntry("tmp/dup.bin", "dup.bin", isDir = false, size = 500L, mode = 0b110_100_100, uid = 0, gid = 0)),
        )
        val state = DiveState(buildDiveAnalysis("example/compact:1.0", "sha256:cfg", "amd64", "linux", listOf(l0, l1)))
        val frame = renderFrame(state, 160, 45, Terminal(ansiLevel = AnsiLevel.NONE))

        // Extract left-pane rows before the cursor positioning for the vertical divider
        val leftRows = frame.split(Regex("\u001B\\[\\d+;1H"))
            .drop(1)
            .take(44)
            .map { it.substringBefore("\u001B[").trimEnd() }

        val layersIdx = leftRows.indexOfFirst { it.contains("Layers") }
        val layerDetailsIdx = leftRows.indexOfFirst { it.contains("Layer Details") }
        val imageDetailsIdx = leftRows.indexOfFirst { it.contains("Image Details") }

        // 2 layers = 1 title + 1 header + 2 rows = 4 rows, plus 1 blank separator line before Layer Details
        (layerDetailsIdx - layersIdx) shouldBe 5
        leftRows[layerDetailsIdx - 1] shouldBe ""
        // Wrapped Command in Layer Details must be followed by a blank separator line before Image Details
        leftRows[imageDetailsIdx - 1] shouldBe ""

        frame shouldContain "Top Wasted Paths:"
        frame shouldContain "Count  Total Space  Path"
        frame shouldContain "/tmp/dup.bin"
    }

    @Test
    fun `layer details height is fixed across layers and tab cycles to scrollable image details`() {
        val entries = (1..25).map { i ->
            TarFileEntry(
                path = "var/cache/file-$i.bin",
                name = "file-$i.bin",
                isDir = false,
                size = (30 - i).toLong() * 100L,
                mode = 0b110_100_100,
                uid = 0,
                gid = 0,
            )
        }
        val l0 = LayerInput(0, "sha256:" + "a".repeat(64), 1000L, "RUN echo " + "x".repeat(180), entries)
        val l1 = LayerInput(1, "sha256:" + "b".repeat(64), 1000L, "RUN short", entries)
        val state = DiveState(buildDiveAnalysis("example/scroll:1.0", "sha256:cfg", "amd64", "linux", listOf(l0, l1)))

        fun imageDetailsRow(frame: String): Int = frame.split(Regex("\u001B\\[\\d+;1H"))
            .drop(1)
            .take(27)
            .map { it.substringBefore("\u001B[").trimEnd() }
            .indexOfFirst { it.contains("Image Details") }

        val frameOnShortLayer = renderFrame(state, 140, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        val imgRowShort = imageDetailsRow(frameOnShortLayer)

        // Switch to layer 0 (long wrapped command) — Image Details must stay on the exact same row
        state.handleKey(DiveKey.Up) shouldBe true
        val frameOnLongLayer = renderFrame(state, 140, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        imageDetailsRow(frameOnLongLayer) shouldBe imgRowShort

        // Tab cycles LAYERS -> FILES -> IMAGE_DETAILS -> LAYERS
        state.focus shouldBe FocusPane.LAYERS
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.FILES
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.IMAGE_DETAILS

        // Bottom wasted path is initially off-screen; End / Down / j scrolls Image Details to reveal it
        frameOnLongLayer.contains("/var/cache/file-25.bin") shouldBe false
        state.handleKey(DiveKey.End) shouldBe true
        val scrolledFrame = renderFrame(state, 140, 28, Terminal(ansiLevel = AnsiLevel.NONE))
        scrolledFrame shouldContain "/var/cache/file-25.bin"

        state.handleKey(DiveKey.Home) shouldBe true
        state.imageDetailsScroll shouldBe 0
        state.handleKey(DiveKey.Char('j')) shouldBe true
        state.imageDetailsScroll shouldBe 1
        state.handleKey(DiveKey.Char('k')) shouldBe true
        state.imageDetailsScroll shouldBe 0

        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.LAYERS
    }

    @Test
    fun `compact layout keeps tab in scope and layout resize preserves current focus`() {
        val layer = LayerInput(
            index = 0,
            digest = "sha256:" + "a".repeat(64),
            sizeBytes = 100L,
            command = "RUN echo ok",
            entries = listOf(TarFileEntry("etc/hosts", "hosts", isDir = false, size = 100L, mode = 0b110_100_100, uid = 0, gid = 0)),
        )
        val state = DiveState(buildDiveAnalysis("example/compact:1.0", "sha256:cfg", "amd64", "linux", listOf(layer)))
        val terminal = Terminal(ansiLevel = AnsiLevel.NONE)

        // Render in compact/stacked mode: Tab only cycles LAYERS <-> FILES
        renderFrame(state, 90, 28, terminal)
        state.focus shouldBe FocusPane.LAYERS
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.FILES
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.LAYERS

        // Pressing 'd' opens details and selects IMAGE_DETAILS; Tab stays there; 'd' restores previous focus
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.FILES
        state.handleKey(DiveKey.Char('d')) shouldBe true
        state.focus shouldBe FocusPane.IMAGE_DETAILS
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.IMAGE_DETAILS
        state.handleKey(DiveKey.Char('d')) shouldBe true
        state.focus shouldBe FocusPane.FILES

        // Resizing from wide (with IMAGE_DETAILS focused) to compact shows details page and keeps focus
        renderFrame(state, 140, 28, terminal)
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.IMAGE_DETAILS
        val compactFromDetails = renderFrame(state, 90, 28, terminal)
        state.focus shouldBe FocusPane.IMAGE_DETAILS
        compactFromDetails shouldContain "Layer Details"
        compactFromDetails shouldContain "Image Details"

        // Resizing from wide (with FILES focused) to compact stays in explorer
        renderFrame(state, 140, 28, terminal)
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.LAYERS
        state.handleKey(DiveKey.Tab) shouldBe true
        state.focus shouldBe FocusPane.FILES
        val compactFromFiles = renderFrame(state, 90, 28, terminal)
        state.focus shouldBe FocusPane.FILES
        compactFromFiles shouldContain "Current Layer Contents"
    }

    @Test
    fun `resizing from small back to large terminal resets layerScroll so all fitting layers show`() {
        val layers = (0 until 7).map { idx ->
            LayerInput(
                index = idx,
                digest = "sha256:" + idx.toString().repeat(64).take(64),
                sizeBytes = 100L,
                command = "RUN step-$idx",
                entries = listOf(
                    TarFileEntry("f$idx.txt", "f$idx.txt", isDir = false, size = 100L, mode = 0b110_100_100, uid = 0, gid = 0),
                ),
            )
        }
        val state = DiveState(buildDiveAnalysis("example/resize:1.0", "sha256:cfg", "amd64", "linux", layers))
        val terminal = Terminal(ansiLevel = AnsiLevel.NONE)

        // Small/compact terminal: last layer (#6) is selected so layerScroll > 0
        val smallFrame = renderFrame(state, 90, 16, terminal)
        smallFrame shouldContain "#6"
        (state.layerScroll > 0) shouldBe true

        // Grow back to large terminal: all 7 layers fit, so layerScroll must reset to 0 (#0 visible)
        val largeFrame = renderFrame(state, 160, 40, terminal)
        state.layerScroll shouldBe 0
        largeFrame shouldContain "#0"
        largeFrame shouldContain "#6"
    }
}
