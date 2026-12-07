package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.image.ProgressEvent
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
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
        val lines = second.split('\n').map { it.replace("\r\u001B[K", "") }.filter { it.isNotBlank() }
        lines shouldHaveSize 1
        lines.single() shouldNotContain "done"
        lines.single() shouldStartWith "  base00000000 ["
        buffer.toString(Charsets.UTF_8).lines().filter { it == "SUMMARY-1.0" } shouldContainExactly listOf("SUMMARY-1.0")
    }
}
