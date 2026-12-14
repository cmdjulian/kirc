package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.image.ProgressEvent
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.Locale

class ProgressRendererTest {
    @Test
    fun `reused console renderer starts every transfer fresh after finish`() {
        val buffer = ByteArrayOutputStream()
        val second = consoleRenderer(buffer).use { renderer ->
            // first transfer (tag 1.0): shared base layer and its own layer
            renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "base00000000", 100, 100)
            renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "tag100000000", 50, 50)
            renderer.finish("SUMMARY-1.0")
            val afterFirst = buffer.size()

            // second transfer (tag 1.1): the shared base layer starts transferring
            renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "base00000000", 10, 100)
            buffer.toByteArray().copyOfRange(afterFirst, buffer.size()).toString(Charsets.UTF_8)
        }

        // no cursor-up that would overwrite the first summary
        Regex("\u001B\\[\\d+A").containsMatchIn(second) shouldBe false
        // blobs of earlier transfers are not reprinted
        second shouldNotContain "tag100000000"
        // the shared layer is shown as in progress, not with a stale final status
        val lines = second
            .replace(Regex("\u001B\\[\\?\\d+[hl]"), "")
            .split('\n')
            .map { it.replace(Regex("\r?\u001B\\[[JK]"), "") }
            .filter { it.isNotBlank() }
        lines shouldHaveSize 2
        lines[0] shouldNotContain "Download complete"
        lines[0] shouldStartWith "  base00000000: Downloading ["
        lines[1] shouldContain "0 blobs (10 B) · transferring..."
        buffer.toString(Charsets.UTF_8).lines().filter { it == "SUMMARY-1.0" } shouldContainExactly listOf("SUMMARY-1.0")
    }

    private val cursorUp = Regex("\u001B\\[(\\d+)A")

    @Test
    fun `console progress keeps blobs in fixed rows and caps the live area`() {
        val buffer = ByteArrayOutputStream()
        consoleRenderer(buffer, maxLiveLines = 5).use { renderer ->
            (0 until 30).forEach { renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "blob%08d".format(Locale.ROOT, it), 0, 1024) }
            renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "blob%08d".format(Locale.ROOT, 0), 1024, 1024)
        }

        val output = buffer.toString(Charsets.UTF_8)
        cursorUp.findAll(output).map { it.groupValues[1].toInt() }.forEach { it shouldBeLessThanOrEqual 5 }
        output.substringAfterLast("blob00000000: Download complete") shouldContain "... 28 more"
    }

    @Test
    fun `console footer shows fixed blob total and switches to finalizing phase`() {
        val buffer = ByteArrayOutputStream()
        // no spinner thread: tick() draws the frame the spinner would draw next
        consoleRenderer(buffer, finalizingLabel = "finalizing archive...").use { renderer ->
            renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "aaaaaaaaaaaa", 0L, 1024L * 1024L, totalBlobs = 2)
            // within the redraw interval of STARTED: not drawn until the next spinner frame
            renderer.onBlobEvent(ProgressEvent.Kind.PROGRESS, "aaaaaaaaaaaa", 512L * 1024L, 1024L * 1024L, totalBlobs = 2)
            renderer.tick()
            buffer.toString(Charsets.UTF_8) shouldContain "0/2 blobs (512.0 KiB) · transferring..."

            // completions are drawn at once
            renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 1024L * 1024L, 1024L * 1024L, totalBlobs = 2)
            renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "bbbbbbbbbbbb", 1024L * 1024L, 1024L * 1024L, totalBlobs = 2)
            buffer.toString(Charsets.UTF_8) shouldContain "2/2 blobs (2.0 MiB) · finalizing archive..."

            val summary = ProgressRenderer.formatSummary(1, 2, 2L * 1024L * 1024L, "exported")
            renderer.finish(summary)
        }
        buffer.toString(Charsets.UTF_8) shouldContain "1 manifests, 2 blobs, 2.0 MiB (2097152 bytes) exported"
    }

    @Test
    fun `non-TTY output formats completed bytes as human-readable with raw bytes`() {
        val buffer = ByteArrayOutputStream()
        val renderer = ProgressRenderer(quiet = false, console = false, out = PrintStream(buffer, true, Charsets.UTF_8))
        renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 2048L, 2048L)
        renderer.finish(ProgressRenderer.formatSummary(1, 1, 2048L, "exported"))

        val text = buffer.toString(Charsets.UTF_8)
        text shouldContain "  aaaaaaaaaaaa: done (2.0 KiB) (2048 bytes)"
        text shouldContain "  1 manifests, 1 blobs, 2.0 KiB (2048 bytes) exported"
    }

    @Test
    fun `console renders QUEUED blobs as Waiting in fixed rows without jumping`() {
        val buffer = ByteArrayOutputStream()
        consoleRenderer(buffer).use { renderer ->
            renderer.onBlobEvent(ProgressEvent.Kind.QUEUED, "aaaaaaaaaaaa", 0L, 1024L, totalBlobs = 3)
            renderer.onBlobEvent(ProgressEvent.Kind.QUEUED, "bbbbbbbbbbbb", 0L, 2048L, totalBlobs = 3)
            renderer.onBlobEvent(ProgressEvent.Kind.QUEUED, "cccccccccccc", 0L, 4096L, totalBlobs = 3)
            val queuedText = buffer.toString(Charsets.UTF_8)
            queuedText shouldContain "  aaaaaaaaaaaa: Waiting"
            queuedText shouldContain "  bbbbbbbbbbbb: Waiting"
            queuedText shouldContain "  cccccccccccc: Waiting"
            queuedText shouldContain "0/3 blobs (0 B) · transferring..."

            renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "bbbbbbbbbbbb", 0L, 2048L, totalBlobs = 3)
            renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 1024L, 1024L, totalBlobs = 3)
            renderer.finish(ProgressRenderer.formatSummary(1, 3, 1024L, "exported"))
        }

        val lastFrame = buffer.toString(Charsets.UTF_8).substringAfterLast("\u001B[?2026h")
        val aIdx = lastFrame.indexOf("aaaaaaaaaaaa: Download complete")
        val bIdx = lastFrame.indexOf("bbbbbbbbbbbb: Downloading")
        val cIdx = lastFrame.indexOf("cccccccccccc: Waiting")
        (aIdx in 0 until bIdx) shouldBe true
        (bIdx < cIdx) shouldBe true
    }

    @Test
    fun `close restores terminal cursor when interrupted before finish`() {
        val buffer = ByteArrayOutputStream()
        val renderer = consoleRenderer(buffer)
        renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "aaaaaaaaaaaa", 0L, 1024L, totalBlobs = 1)
        buffer.toString(Charsets.UTF_8) shouldContain "\u001B[?25l"

        renderer.close()
        buffer.toString(Charsets.UTF_8) shouldContain "\u001B[?25h"
    }

    @Test
    fun `console lines, the more line and the footer are clipped to the terminal width`() {
        val buffer = ByteArrayOutputStream()
        val renderer = ProgressRenderer(
            quiet = false,
            console = true,
            out = PrintStream(buffer, true, Charsets.UTF_8),
            maxLiveLines = 4,
            spinnerIntervalMs = 0L,
            terminalWidth = { 20 },
        )
        (0 until 5).forEach { renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "blob%08d".format(Locale.ROOT, it), 0, 1024) }
        renderer.finish("SUMMARY")

        val rows = buffer.toString(Charsets.UTF_8)
            .replace(Regex("\u001B\\[[?0-9;]*[A-Za-z]"), "")
            .split('\n')
            .map { it.replace("\r", "") }
        rows.filter { it.length > 19 } shouldBe emptyList()
        ("  blob00000000: Dow" in rows) shouldBe true
        ("  ... 2 more" in rows) shouldBe true
    }

    /**
     * A console renderer without a spinner thread (`spinnerIntervalMs = 0`), so only the events (and [ProgressRenderer.tick])
     * draw and the output is deterministic; close it (`use`) to remove its shutdown hook.
     */
    private fun consoleRenderer(
        buffer: ByteArrayOutputStream,
        maxLiveLines: Int = ProgressRenderer.DEFAULT_MAX_LIVE_LINES,
        finalizingLabel: String = "finalizing...",
    ): ProgressRenderer = ProgressRenderer(
        quiet = false,
        console = true,
        out = PrintStream(buffer, true, Charsets.UTF_8),
        maxLiveLines = maxLiveLines,
        finalizingLabel = finalizingLabel,
        spinnerIntervalMs = 0L,
    )
}
