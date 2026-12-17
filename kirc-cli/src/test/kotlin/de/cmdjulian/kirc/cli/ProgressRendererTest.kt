package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors
import de.cmdjulian.kirc.cli.service.LayerProgress
import de.cmdjulian.kirc.image.ProgressEvent
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.Locale

class ProgressRendererTest {
    private fun ProgressRenderer.event(
        kind: ProgressEvent.Kind,
        key: String,
        bytes: Long,
        total: Long,
        totalBlobs: Int? = null,
        isLayer: Boolean = true,
    ): Boolean = update(LayerProgress(kind, key, bytes, total, totalBlobs, isLayer))

    @Test
    fun `blobs keep their rows in the order they appeared`() {
        val bars = ProgressRenderer()
        bars.event(ProgressEvent.Kind.QUEUED, "aaaaaaaaaaaa", 0, 1024, totalBlobs = 3)
        bars.event(ProgressEvent.Kind.QUEUED, "bbbbbbbbbbbb", 0, 2048, totalBlobs = 3)
        bars.event(ProgressEvent.Kind.QUEUED, "cccccccccccc", 0, 4096, totalBlobs = 3)
        bars.event(ProgressEvent.Kind.STARTED, "bbbbbbbbbbbb", 1024, 2048, totalBlobs = 3)
        bars.event(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 1024, 1024, totalBlobs = 3)

        bars.rows(10) shouldContainExactly listOf(
            "  aaaaaaaaaaaa: ✔ Done",
            "  bbbbbbbbbbbb: [==========>         ]  50% 1.0 KiB / 2.0 KiB",
            "  cccccccccccc: Waiting",
        )
        bars.counter() shouldBe "1/3 · 2.0 KiB"
        bars.allDone() shouldBe false
    }

    @Test
    fun `a blob read from the blob cache shows as cached like a done one and is counted`() {
        val bars = ProgressRenderer()
        bars.update(LayerProgress(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 1024, 1024, cached = true)) shouldBe true
        bars.event(ProgressEvent.Kind.COMPLETED, "bbbbbbbbbbbb", 2048, 2048)
        bars.update(LayerProgress(ProgressEvent.Kind.COMPLETED, "cccccccccccc", 10, 10, isLayer = false, cached = true))

        bars.rows(10) shouldContainExactly listOf("  aaaaaaaaaaaa: ✔ Cached", "  bbbbbbbbbbbb: ✔ Done", "  cccccccccccc: ✔ Cached")
        bars.cachedLayers() shouldBe 1
        bars.layerCount() shouldBe 2
    }

    @Test
    fun `a finished blob or the last queued one is worth drawing at once, progress is not`() {
        val bars = ProgressRenderer()
        bars.event(ProgressEvent.Kind.QUEUED, "aaaaaaaaaaaa", 0, 10, totalBlobs = 2) shouldBe false
        bars.event(ProgressEvent.Kind.QUEUED, "bbbbbbbbbbbb", 0, 10, totalBlobs = 2) shouldBe true
        bars.event(ProgressEvent.Kind.PROGRESS, "aaaaaaaaaaaa", 5, 10) shouldBe false
        bars.event(ProgressEvent.Kind.EXISTED, "aaaaaaaaaaaa", 0, 10) shouldBe true
        bars.event(ProgressEvent.Kind.MOUNTED, "bbbbbbbbbbbb", 0, 10) shouldBe true
        bars.rows(10) shouldContainExactly listOf("  aaaaaaaaaaaa: ✔ Already exists", "  bbbbbbbbbbbb: ✔ Mounted")
        bars.allDone() shouldBe true
    }

    @Test
    fun `the layer count leaves out config blobs and layers that were only queued`() {
        val bars = ProgressRenderer()
        bars.event(ProgressEvent.Kind.COMPLETED, "config000000", 100, 100, isLayer = false)
        bars.event(ProgressEvent.Kind.COMPLETED, "layer0000001", 1000, 1000)
        bars.event(ProgressEvent.Kind.STARTED, "layer0000002", 10, 2000)
        bars.event(ProgressEvent.Kind.QUEUED, "layer0000003", 0, 4000)

        bars.knownLayers() shouldBe 3
        bars.layerCount() shouldBe 2
        bars.layerBytes() shouldBe 3000L
        bars.counter() shouldBe "1/3 · 1.1 KiB"
    }

    @Test
    fun `more blobs than rows end with how many are not shown`() {
        val bars = ProgressRenderer()
        (0 until 30).forEach { bars.event(ProgressEvent.Kind.STARTED, "blob%08d".format(Locale.ROOT, it), 0, 1024) }

        val rows = bars.rows(5)
        rows.size shouldBe 5
        rows.last() shouldBe "  ... 26 more"
    }

    @Test
    fun `a blob of unknown size shows its bytes without a bar`() {
        val bars = ProgressRenderer()
        bars.event(ProgressEvent.Kind.PROGRESS, "aaaaaaaaaaaa", 2048, 0)
        bars.rows(1) shouldContainExactly listOf("  aaaaaaaaaaaa: 2.0 KiB")
        bars.isEmpty shouldBe false
    }

    @Test
    fun `keys of different lengths keep the statuses in one column`() {
        val bars = ProgressRenderer()
        bars.event(ProgressEvent.Kind.COMPLETED, "config", 10, 10, isLayer = false)
        bars.event(ProgressEvent.Kind.QUEUED, "aaaaaaaaaaaa", 0, 10)
        bars.rows(10) shouldContainExactly listOf("  config:       ✔ Done", "  aaaaaaaaaaaa: Waiting")
    }

    @Test
    fun `finished rows get a green mark, a cached one is dimmed`() {
        val green = TextColors.green("✔")
        ProgressRenderer.styleRow("  aaaaaaaaaaaa: ✔ Done") shouldBe "  aaaaaaaaaaaa: $green Done"
        ProgressRenderer.styleRow("  aaaaaaaaaaaa: ✔ Cached") shouldBe "  aaaaaaaaaaaa: $green${TextColors.gray(" Cached")}"
        ProgressRenderer.styleRow("  aaaaaaaaaaaa: Waiting") shouldBe "  aaaaaaaaaaaa: Waiting"
    }

    @Test
    fun `lines are clipped by code points`() {
        ProgressRenderer.clip("✔ abcdef", 4) shouldBe "✔ ab"
        ProgressRenderer.clip("short", 10) shouldBe "short"
        ProgressRenderer.clip("short", -1) shouldBe ""
    }
}
