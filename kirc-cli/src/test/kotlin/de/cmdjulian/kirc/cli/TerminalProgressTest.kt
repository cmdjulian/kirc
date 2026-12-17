package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.LayerProgress
import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.cli.service.RegistryBlobStream
import de.cmdjulian.kirc.cli.service.reportingRead
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class TerminalProgressTest {
    private val ansi = Regex("\u001b\\[[?0-9;]*[A-Za-z]")
    private val cursorUp = Regex("\u001B\\[(\\d+)A")

    /**
     * The lines the view leaves on the terminal: each frame moves the cursor up over the live area and redraws it, so
     * the lines are replayed on a list of rows.
     */
    private fun screen(out: ByteArrayOutputStream): List<String> {
        val rows = ArrayList<String>()
        var row = 0
        val text = out.toString(Charsets.UTF_8)
        var i = 0
        val line = StringBuilder()
        fun flushLine() {
            while (rows.size <= row) rows += ""
            rows[row] = line.toString()
            line.clear()
        }
        while (i < text.length) {
            val match = ansi.matchAt(text, i)
            if (match != null) {
                val up = cursorUp.matchEntire(match.value)
                if (up != null) row -= up.groupValues[1].toInt()
                // clear to the end of the screen: the rows below the cursor go away
                if (match.value == "\u001B[J") while (rows.size > row) rows.removeAt(rows.size - 1)
                i += match.value.length
                continue
            }
            when (val c = text[i]) {
                '\r' -> line.clear()

                '\n' -> {
                    flushLine()
                    row++
                }

                else -> line.append(c)
            }
            i++
        }
        return rows
    }

    private fun view(out: ByteArrayOutputStream, clock: () -> Long = { 0L }, width: Int = 200, blankLineAfter: Boolean = true) =
        TerminalProgress(
            enabled = true,
            out = PrintStream(out, true, Charsets.UTF_8),
            clock = clock,
            frameMillis = 0L,
            terminalWidth = { width },
            blankLineAfter = blankLineAfter,
        )

    @Test
    fun `finished steps stay as a checklist with their durations and one blank line before the report`() {
        val out = ByteArrayOutputStream()
        var now = 0L
        view(out, clock = { now }).track { steps ->
            steps.step("Resolving app:1")
            now += 1200
            steps.step("Fetching the details of 3 vulnerabilities")
            steps.advance(2, 3)
            now += 300
        }

        screen(out) shouldContainExactly listOf("✔ Resolving app:1 (1.2s)", "✔ Fetching the details of 3 vulnerabilities (0.3s)", "")
        out.toString(Charsets.UTF_8) shouldContain "2/3"
        out.toString(Charsets.UTF_8) shouldEndWith "\u001B[?25h\n"
    }

    @Test
    fun `without a report no blank line follows the steps`() {
        val out = ByteArrayOutputStream()
        view(out, blankLineAfter = false).track { it.step("Tagging app:1 as 2") }
        screen(out) shouldContainExactly listOf("✔ Tagging app:1 as 2 (0.0s)")
    }

    @Test
    fun `a transfer shows a bar per layer under its line and collapses to one line`() {
        val out = ByteArrayOutputStream()
        var now = 0L
        val progress = view(out, clock = { now })
        progress.step("Resolving app:1")
        progress.transfer("Copying", finalizing = "writing layout...")
        progress.layer(LayerProgress(ProgressEvent.Kind.QUEUED, "config000000", 0, 100, totalBlobs = 3, isLayer = false))
        progress.layer(LayerProgress(ProgressEvent.Kind.QUEUED, "aaaaaaaaaaaa", 0, 1024 * 1024, totalBlobs = 3))
        progress.layer(LayerProgress(ProgressEvent.Kind.QUEUED, "bbbbbbbbbbbb", 0, 2 * 1024 * 1024, totalBlobs = 3))
        progress.layer(LayerProgress(ProgressEvent.Kind.STARTED, "aaaaaaaaaaaa", 512 * 1024, 1024 * 1024, totalBlobs = 3))
        progress.tick()

        val live = screen(out)
        live[0] shouldBe "✔ Resolving app:1 (0.0s)"
        live[1] shouldContain "Copying 2 layers  0/2 · 512.0 KiB  0.0s"
        live.subList(2, 5) shouldContainExactly listOf(
            "  config000000: Waiting",
            "  aaaaaaaaaaaa: [==========>         ]  50% 512.0 KiB / 1.0 MiB",
            "  bbbbbbbbbbbb: Waiting",
        )

        progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, "config000000", 100, 100, totalBlobs = 3, isLayer = false))
        progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 1024 * 1024, 1024 * 1024, totalBlobs = 3))
        progress.layer(LayerProgress(ProgressEvent.Kind.EXISTED, "bbbbbbbbbbbb", 0, 2 * 1024 * 1024, totalBlobs = 3))
        screen(out)[1] shouldContain "2/2 · 1.0 MiB · writing layout..."
        now += 2100
        progress.close()

        screen(out) shouldContainExactly listOf("✔ Resolving app:1 (0.0s)", "✔ Copying 2 layers · 3.0 MiB (2.1s)", "")
    }

    @Test
    fun `a transfer with a subject names it, a single layer is a layer`() {
        val out = ByteArrayOutputStream()
        view(out, blankLineAfter = false).use { progress ->
            progress.transfer("Syncing", "v1")
            progress.step("never shown before the transfer is done")
            progress.transfer("Syncing", "v2")
            progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 2048, 2048))
        }
        screen(out) shouldContainExactly listOf(
            "✔ Syncing v1 (0.0s)",
            "✔ never shown before the transfer is done (0.0s)",
            "✔ Syncing 1 layer of v2 · 2.0 KiB (0.0s)",
        )
    }

    @Test
    fun `layers without a transfer step get one`() {
        val out = ByteArrayOutputStream()
        view(out, blankLineAfter = false).use { progress ->
            progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 10, 10))
        }
        screen(out) shouldContainExactly listOf("✔ Transferring 1 layer · 10 B (0.0s)")
    }

    @Test
    fun `layer reads report as layers of the running transfer`() {
        val out = ByteArrayOutputStream()
        val content = ByteArray(3 * ProgressEvent.PROGRESS_STEP.toInt()) { it.toByte() }
        val layer = Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(content), content.size.toLong())
        view(out, blankLineAfter = false).use { progress ->
            progress.transfer("Reading")
            reportingRead(ByteArrayInputStream(content), layer, progress, 1).use { input ->
                input.read() shouldBe 0
                input.skip(10)
                input.readAllBytes()
            }
        }
        screen(out) shouldContainExactly listOf("✔ Reading 1 layer · 1.5 MiB (0.0s)")
        reportingRead(ByteArrayInputStream(content), layer, OperationProgress.None).javaClass shouldBe ByteArrayInputStream::class.java
    }

    /** [content] as a registry blob the library reported as read from the blob cache. */
    private fun cachedBlob(content: ByteArray) =
        RegistryBlobStream(ByteArrayInputStream(content), content.size.toLong(), drain = false, AtomicBoolean(true))

    @Test
    fun `layers read from the blob cache are counted on the finished line`() {
        val out = ByteArrayOutputStream()
        var now = 0L
        val content = ByteArray(1024)
        val layers = (1..3).map { Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(byteArrayOf(it.toByte())), 1024) }
        view(out, clock = { now }, blankLineAfter = false).use { progress ->
            progress.transfer("Reading")
            reportingRead(cachedBlob(content), layers[0], progress, 3).use { it.readAllBytes() }
            reportingRead(cachedBlob(content), layers[1], progress, 3).use { it.readAllBytes() }
            screen(out).last() shouldBe "  ${layers[1].digest.hex.take(12)}: ✔ Cached"
            reportingRead(ByteArrayInputStream(content), layers[2], progress, 3).use { it.readAllBytes() }
            now = 300
        }
        screen(out) shouldContainExactly listOf("✔ Reading 3 layers · 3.0 KiB (2 cached, 0.3s)")
    }

    @Test
    fun `a layer closed before its end is done`() {
        val updates = ArrayList<LayerProgress>()
        val progress = object : OperationProgress {
            override fun layer(update: LayerProgress) {
                updates += update
            }
        }
        val layer = Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(ByteArray(100)), 100)
        reportingRead(ByteArrayInputStream(ByteArray(100)), layer, progress).close()
        updates.map { it.kind } shouldContainExactly listOf(ProgressEvent.Kind.STARTED, ProgressEvent.Kind.COMPLETED)
        updates.last().bytes shouldBe 100L
    }

    @Test
    fun `the live area is capped and every line is clipped to the terminal`() {
        val out = ByteArrayOutputStream()
        TerminalProgress(
            enabled = true,
            out = PrintStream(out, true, Charsets.UTF_8),
            frameMillis = 0L,
            terminalWidth = { 20 },
            maxLiveLines = 5,
        ).use { progress ->
            progress.transfer("Copying a very long image name")
            (0 until 30).forEach {
                progress.layer(LayerProgress(ProgressEvent.Kind.STARTED, "blob%08d".format(Locale.ROOT, it), 0, 1024))
                progress.tick()
            }
            val text = out.toString(Charsets.UTF_8)
            cursorUp.findAll(text).map { it.groupValues[1].toInt() }.forEach { it shouldBeLessThanOrEqual 5 }
            val rows = screen(out)
            rows.filter { it.codePointCount(0, it.length) > 19 } shouldBe emptyList()
            rows.last() shouldBe "  ... 27 more"
        }
    }

    @Test
    fun `a failing operation marks the running step failed, without a blank line`() {
        val out = ByteArrayOutputStream()
        val progress = view(out)

        shouldThrow<IllegalStateException> {
            progress.track { steps ->
                steps.step("Querying OSV for 4 packages")
                error("OSV is down")
            }
        }

        screen(out) shouldContainExactly listOf("✘ Querying OSV for 4 packages (0.0s)")
        progress.step("after close")
        progress.advance(1, 2)
        progress.layer(LayerProgress(ProgressEvent.Kind.STARTED, "aaaaaaaaaaaa", 0, 1))
        out.toString(Charsets.UTF_8) shouldNotContain "after close"
        out.toString(Charsets.UTF_8) shouldContain "\u001B[?25h"
    }

    @Test
    fun `a terminal of unknown width clips nothing`() {
        val out = ByteArrayOutputStream()
        view(out, width = 0, blankLineAfter = false).use {
            it.step("Resolving app:1")
            it.step("Listing the tags")
        }
        screen(out) shouldContainExactly listOf("✔ Resolving app:1 (0.0s)", "✔ Listing the tags (0.0s)")
    }

    @Test
    fun `step texts are sanitized`() {
        val out = ByteArrayOutputStream()
        view(out, blankLineAfter = false).use { it.step("Resolving evil\u001B[2J\nimage") }
        out.toString(Charsets.UTF_8) shouldNotContain "\u001B[2J"
    }

    @Test
    fun `the spinner thread redraws until closed`() {
        val out = ByteArrayOutputStream()
        TerminalProgress(enabled = true, out = PrintStream(out, true, Charsets.UTF_8), frameMillis = 5L, terminalWidth = { 80 }).use {
            it.step("Waiting for the registry")
            Thread.sleep(60)
        }
        Thread.getAllStackTraces().keys.filter { it.name == "kirc-progress-spinner" && it.isAlive } shouldBe emptyList()
        out.toString(Charsets.UTF_8).split("Waiting for the registry").size.let { it > 3 } shouldBe true
    }

    @Test
    fun `a failed transfer keeps what it was doing instead of a bare verb`() {
        val out = ByteArrayOutputStream()
        shouldThrow<IllegalStateException> {
            view(out).track { steps ->
                steps.step("Resolving app:1")
                steps.transfer("Pulling")
                error("404")
            }
        }
        screen(out) shouldContainExactly listOf("✔ Resolving app:1 (0.0s)", "✘ Pulling layers (0.0s)")

        val withSubject = ByteArrayOutputStream()
        shouldThrow<IllegalStateException> {
            view(withSubject).track { steps ->
                steps.transfer("Copying", subject = "v1")
                steps.layer(LayerProgress(ProgressEvent.Kind.QUEUED, "aaaaaaaaaaaa", 0, 1024, totalBlobs = 1))
                error("404")
            }
        }
        screen(withSubject) shouldContainExactly listOf("✘ Copying 1 layer of v1 (0.0s)")
    }

    @Test
    fun `a disabled view prints nothing`() {
        val out = ByteArrayOutputStream()
        TerminalProgress(enabled = false, out = PrintStream(out, true, Charsets.UTF_8)).track { steps ->
            steps.step("Resolving app:1")
            steps.advance(1, 2)
            steps.transfer("Copying")
            steps.layer(LayerProgress(ProgressEvent.Kind.STARTED, "aaaaaaaaaaaa", 0, 1))
            steps.tick()
            steps.fail()
        }
        out.size() shouldBe 0
    }
}
