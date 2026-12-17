package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.CachedBlob
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/** The rich views of `cache ls` and `cache prune`. */
class CacheViewTest {
    private val gib = 1L shl 30
    private val now = 10L * 24 * 60 * 60 * 1000

    private fun blob(n: Int, size: Long, ageMillis: Long) = CachedBlob("sha256:" + n.toString().repeat(64).take(64), size, now - ageMillis)

    private fun plain(text: String) = text.replace(Regex("\u001B\\[[0-9;]*m"), "")

    @Test
    fun `ls shows a usage bar against the limit and the largest blobs`() {
        val blobs = listOf(
            blob(1, 2 * gib, 60_000),
            blob(2, gib, 3 * 60 * 60 * 1000L),
            blob(3, 100, 2 * 24 * 60 * 60 * 1000L),
            blob(4, 50, 0),
            blob(5, 40, 0),
            blob(6, 30, 0),
        )
        val output = CacheLsOutput("/home/me/.cache/kirc/blobs", blobs.size, blobs.sumOf { it.size }, 10 * gib)
        val text = renderCacheLs(output, blobs, ReportView(testTerminal(100)), now)

        text shouldContain "Path          /home/me/.cache/kirc/blobs"
        text shouldContain "Used          ${"█".repeat(7)}${"░".repeat(17)} 3.0 GiB of 10.0 GiB (30%)"
        text shouldContain "Blobs         6 · last used just now, least recently 2 days ago"
        text shouldContain "══ Largest blobs (5 of 6)"
        text shouldContain "111111111111  2.0 GiB   66.7%"
        text shouldContain "(1 min ago)"
        text shouldContain "(3 h ago)"
        text shouldNotContain "666666666666"
    }

    @Test
    fun `the usage bar is full and red over the limit, and a limit of 0 has none`() {
        plain(usage(20, 10, colored = false)) shouldBe "${"█".repeat(24)}  20 B of 10 B (200%)"
        plain(usage(0, 10, colored = false)) shouldBe "${"░".repeat(24)}  0 B of 10 B (0%)"
        // a byte in the cache shows at least one block
        plain(usage(1, gib, colored = false)) shouldContain "█${"░".repeat(23)}"
        plain(usage(9, 10)) shouldContain "${"█".repeat(21)}${"░".repeat(3)}"
        plain(usage(5, 0, colored = false)) shouldBe "5 B (limit 0: no blobs are added)"
        limitText(0) shouldBe "0 (no blobs are added)"
    }

    @Test
    fun `prune shows what was removed and the usage before and after`() {
        val output = CachePruneOutput("/c", removed = 2, freedBytes = gib, blobs = 1, bytes = gib, limit = 4 * gib, all = true, 3, 2 * gib)
        val text = renderCachePrune(output, ReportView(testTerminal(100)))
        text shouldContain "Removed       2 blobs · 1.0 GiB (--all)"
        text shouldContain "Before        ${"█".repeat(12)}${"░".repeat(12)} 2.0 GiB of 4.0 GiB (50%) · 3 blobs"
        text shouldContain "After         ${"█".repeat(6)}${"░".repeat(18)} 1.0 GiB of 4.0 GiB (25%) · 1 blob"
    }

    @Test
    fun `ages read in minutes, hours and days`() {
        ago(now, now) shouldBe "just now"
        ago(now - 5 * 60_000, now) shouldBe "5 min ago"
        ago(now - 2 * 60 * 60_000, now) shouldBe "2 h ago"
        ago(now - 24 * 60 * 60_000L, now) shouldBe "1 day ago"
        ago(now - 3 * 24 * 60 * 60_000L, now) shouldBe "3 days ago"
        ago(now + 1000, now) shouldBe "just now"
    }
}
