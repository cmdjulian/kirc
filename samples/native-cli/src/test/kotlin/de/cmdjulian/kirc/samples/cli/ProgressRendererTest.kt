package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.image.ProgressEvent
import io.kotest.matchers.collections.shouldBeEmpty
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

class ProgressRendererTest {
    @Test
    fun `reused console renderer starts every transfer fresh after finish`() {
        val buffer = ByteArrayOutputStream()
        val renderer = ProgressRenderer(quiet = false, console = true, out = PrintStream(buffer, true, Charsets.UTF_8))

        // first transfer (tag 1.0): shared base layer and its own layer
        renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "base00000000", 100, 100)
        renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "tag100000000", 50, 50)
        renderer.finish("SUMMARY-1.0")
        val afterFirst = buffer.size()

        // second transfer (tag 1.1): the shared base layer starts transferring
        renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "base00000000", 10, 100)
        val second = buffer.toByteArray().copyOfRange(afterFirst, buffer.size()).toString(Charsets.UTF_8)

        // no cursor-up that would overwrite the first summary
        Regex("\u001B\\[\\d+A").containsMatchIn(second) shouldBe false
        // blobs of earlier transfers are not reprinted
        second shouldNotContain "tag100000000"
        // the shared layer is shown as in progress, not with a stale final status
        val lines = second.split('\n').map { it.replace(Regex("\r\u001B\\[[JK]"), "") }.filter { it.isNotBlank() }
        lines shouldHaveSize 1
        lines.single() shouldNotContain "done"
        lines.single() shouldStartWith "  base00000000 ["
        buffer.toString(Charsets.UTF_8).lines().filter { it == "SUMMARY-1.0" } shouldContainExactly listOf("SUMMARY-1.0")
    }

    private val cursorUp = Regex("\u001B\\[(\\d+)A")

    @Test
    fun `console progress prints finished blobs once and redraws only the in-flight ones`() {
        val buffer = ByteArrayOutputStream()
        val renderer = ProgressRenderer(quiet = false, console = true, out = PrintStream(buffer, true, Charsets.UTF_8))

        // more blobs than a terminal has rows, at most two in flight at a time
        val keys = (0 until 60).map { "blob%08d".format(it) }
        renderer.onBlobEvent(ProgressEvent.Kind.STARTED, keys[0], 0, 1024)
        for (i in 1 until keys.size) {
            renderer.onBlobEvent(ProgressEvent.Kind.STARTED, keys[i], 0, 1024)
            renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, keys[i - 1], 1024, 1024)
        }
        renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, keys.last(), 1024, 1024)

        val output = buffer.toString(Charsets.UTF_8)
        // the cursor never moves up further than the in-flight blobs, so the block always fits on the screen
        cursorUp.findAll(output).map { it.groupValues[1].toInt() }.forEach { it shouldBeLessThanOrEqual 2 }
        // every finished blob is printed exactly once instead of on every redraw
        keys.filter { key -> Regex("$key: done").findAll(output).count() != 1 }.shouldBeEmpty()
    }

    @Test
    fun `console progress caps the live area when more blobs are in flight than it may show`() {
        val buffer = ByteArrayOutputStream()
        val renderer = ProgressRenderer(
            quiet = false,
            console = true,
            out = PrintStream(buffer, true, Charsets.UTF_8),
            maxLiveLines = 5,
        )

        (0 until 30).forEach { renderer.onBlobEvent(ProgressEvent.Kind.STARTED, "blob%08d".format(it), 0, 1024) }
        renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, "blob%08d".format(0), 1024, 1024)

        val output = buffer.toString(Charsets.UTF_8)
        cursorUp.findAll(output).map { it.groupValues[1].toInt() }.forEach { it shouldBeLessThanOrEqual 5 }
        output.substringAfterLast("blob00000000: done") shouldContain "... 25 more in progress"
    }
}
