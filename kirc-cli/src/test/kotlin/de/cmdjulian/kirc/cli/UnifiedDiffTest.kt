package de.cmdjulian.kirc.cli

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class UnifiedDiffTest {
    private fun lines(range: IntRange, change: (Int) -> String? = { "line $it" }) = range.mapNotNull(change).joinToString("") { "$it\n" }

    @Test
    fun `a change gets three lines of context and a hunk header`() {
        val a = lines(1..10)
        val b = lines(1..10) { if (it == 5) "line five" else "line $it" }
        unifiedDiff(a, b) shouldContainExactly listOf(
            "@@ -2,7 +2,7 @@",
            " line 2",
            " line 3",
            " line 4",
            "-line 5",
            "+line five",
            " line 6",
            " line 7",
            " line 8",
        )
    }

    @Test
    fun `changes close together share a hunk, distant ones get their own`() {
        val a = lines(1..30)
        val near = lines(1..30) { if (it == 5 || it == 11) "x$it" else "line $it" }
        unifiedDiff(a, near).count { it.startsWith("@@") } shouldBe 1
        unifiedDiff(a, near).first() shouldBe "@@ -2,13 +2,13 @@"

        val far = lines(1..30) { if (it == 5 || it == 20) "x$it" else "line $it" }
        unifiedDiff(a, far).filter { it.startsWith("@@") } shouldContainExactly listOf("@@ -2,7 +2,7 @@", "@@ -17,7 +17,7 @@")
    }

    @Test
    fun `removed and added lines at the edges, a single line range without count`() {
        unifiedDiff("a\nb\n", "b\n") shouldContainExactly listOf("@@ -1,2 +1 @@", "-a", " b")
        unifiedDiff("b\n", "b\nc\n") shouldContainExactly listOf("@@ -1 +1,2 @@", " b", "+c")
        // a new file: everything added
        unifiedDiff("", "x\ny\n") shouldContainExactly listOf("@@ -0,0 +1,2 @@", "+x", "+y")
        unifiedDiff("x\n", "") shouldContainExactly listOf("@@ -1 +0,0 @@", "-x")
    }

    @Test
    fun `a missing newline at the end is marked`() {
        unifiedDiff("a\nb", "a\nb\n") shouldContainExactly listOf("@@ -1,2 +1,2 @@", " a", "-b", "\\ No newline at end of file", "+b")
        unifiedDiff("a\r\nb\r\n", "a\r\nc\r\n") shouldContainExactly listOf("@@ -1,2 +1,2 @@", " a", "-b", "+c")
    }

    @Test
    fun `equal texts have no hunk, interleaved edits are minimal`() {
        unifiedDiff("same\n", "same\n").shouldBeEmpty()
        unifiedDiff("", "").shouldBeEmpty()
        val diff = unifiedDiff("a\nb\nc\nd\ne\n", "a\nx\nc\ny\ne\nf\n")
        diff.count { it.startsWith("-") } shouldBe 2
        diff.count { it.startsWith("+") } shouldBe 3
        diff.count { it.startsWith(" ") } shouldBe 3
    }

    @Test
    fun `texts too different for the edit search are replaced as a whole`() {
        val a = lines(1..2_500) { "a$it" }
        val b = lines(1..2_500) { "b$it" }
        val diff = unifiedDiff(a, b)
        diff.first() shouldBe "@@ -1,2500 +1,2500 @@"
        diff.count { it.startsWith("-") } shouldBe 2_500
        diff.count { it.startsWith("+") } shouldBe 2_500
    }
}
