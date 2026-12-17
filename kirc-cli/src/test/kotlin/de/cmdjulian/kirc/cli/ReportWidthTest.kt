package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/** Rulers, tables and key-value blocks of a report use the whole terminal and end at the same column. */
class ReportWidthTest {
    private fun plain(text: String) = text.replace(Regex("\u001B\\[[0-9;]*m"), "")

    private fun terminal(width: Int) = Terminal(ansiLevel = AnsiLevel.NONE, width = width, height = 40, interactive = false)

    @Test
    fun `a report is as wide as the terminal`() {
        reportWidth(terminal(100)) shouldBe 100
        reportWidth(terminal(240)) shouldBe 240
        reportWidth(terminal(10)) shouldBe 42
        contentWidth(terminal(240)) shouldBe 238
        plain(sectionTitleLine("Layers", terminal(240))).length shouldBe 240
        plain(sectionTitleLine("Layers", terminal(90))).length shouldBe 90
    }

    @Test
    fun `fixed column widths get the rest of the width on the last column`() {
        fillWidth(listOf(5, 10), 30) shouldContainExactly listOf(5, 25)
        fillWidth(listOf(5, 30), 30) shouldContainExactly listOf(5, 30)
        fillWidth(emptyList(), 30) shouldBe emptyList()
    }

    @Test
    fun `rulers, tables and key-value blocks of a wide terminal all end at its last column`() {
        val view = ReportView(terminal(240))
        view.section("Packages")
        view.table(listOf(TableColumn("Name"), TableColumn("Version", whole = true)), listOf(listOf("openssl", "3.1.4")))
        view.keyValues(listOf("Image" to "alpine:3.21"))
        view.section("Rules")
        view.widget(
            sectionTable(expand = 1) {
                header { row("Key", "Value") }
                body { row("a", "b") }
            },
        )
        val lines = view.text().lines()

        val rulers = lines.filter { it.startsWith("══ ") }
        rulers.map { it.length } shouldContainExactly listOf(240, 240)
        // the rule under each table header spans the content width, after the indentation
        lines.filter { it.trimStart().startsWith("─") }.map { it.length } shouldContainExactly listOf(240, 240)
        lines.all { it.length <= 240 } shouldBe true
    }

    @Test
    fun `cells wrap after spaces, slashes and hyphens inside words, and only cut a word wider than the column`() {
        wrapCell("golang.org/x/crypto", 14) shouldContainExactly listOf("golang.org/x/", "crypto")
        wrapCell("apt-get install -y curl", 10) shouldContainExactly listOf("apt-get", "install -y", "curl")
        wrapCell("rockcraft-ubuntu-49a17f", 12) shouldContainExactly listOf("rockcraft-", "ubuntu-", "49a17f")
        wrapCell("sha256:0123456789abcdef", 8) shouldContainExactly listOf("sha256:0", "12345678", "9abcdef")
        wrapCell("a  b   c", 20) shouldContainExactly listOf("a b c")
        wrapCell("short", 20) shouldContainExactly listOf("short")
        wrapCell("", 5) shouldContainExactly listOf("")
        wrapCell("one\ntwo", 10) shouldContainExactly listOf("one", "two")
        // a tree's indentation is kept, also on the first line
        wrapCell("    └── name", 20, keepIndent = true) shouldContainExactly listOf("    └── name")
        // a leading double dash is no break: the word is cut
        wrapCell("--config.env x", 10) shouldContainExactly listOf("--config.e", "nv x")
    }

    @Test
    fun `a cell cut after its last line ends with an ellipsis, at a space where one is near`() {
        wrapCell("one two three four five six", 9, maxLines = 2) shouldContainExactly listOf("one two", "three…")
        wrapCell("one two three four", 20, maxLines = 1) shouldContainExactly listOf("one two three four")
        wrapCell("abcdefghijklmnopqrstuvwxyz", 10, maxLines = 1) shouldContainExactly listOf("abcdefghi…")
        wrapCell("aaaa bbbbbbbbb cccc", 10, maxLines = 1) shouldContainExactly listOf("aaaa…")
    }

    @Test
    fun `a fitted table wraps a long cell at word boundaries, right-aligns sizes and caps cells at maxLines`() {
        val view = ReportView(terminal(70))
        view.table(
            listOf(
                TableColumn("Size", whole = true, right = true),
                TableColumn("Command", maxLines = 2),
            ),
            listOf(
                listOf("1.0 KiB", "RUN /bin/sh -c apt-get update && apt-get install -y curl ca-certificates gnupg lsb-release"),
                listOf("12 B", "COPY app /app"),
            ),
        )
        val lines = view.text().lines()
        lines[0] shouldContain "   Size"
        lines[2] shouldBe "   1.0 KiB  RUN /bin/sh -c apt-get update && apt-get install -y curl"
        lines[3] shouldBe "            ca-certificates gnupg lsb-release"
        lines[4] shouldBe "      12 B  COPY app /app"
        lines.all { it.length <= 70 } shouldBe true
    }

    @Test
    fun `a column's maxWidth keeps a long cell from widening it`() {
        naturalWidths(
            listOf(TableColumn("Fixed in", maxWidth = 10), TableColumn("ID")),
            listOf(listOf("1.2.3 / 1.3.4 / 1.4.5", "GHSA-1")),
        ) shouldContainExactly listOf(10, 6)
    }

    @Test
    fun `a styled value wraps like a plain one and keeps its styles and links whole`() {
        val target = "https://github.com/org/repo/.github/workflows/release.yml@refs/tags/v1"
        val link = "\u001B]8;;https://example.com/a\u001B\\$target\u001B]8;;\u001B\\"
        val wrapped = wrapStyled("\u001B[90m$link\u001B[39m", 30)
        val visible = plain(wrapped).replace(Regex("\u001B]8;;[^\u001B]*\u001B\\\\"), "")
        visible.lines().forEach { (it.length <= 30) shouldBe true }
        visible.replace("\n", "") shouldBe "https://github.com/org/repo/.github/workflows/release.yml@refs/tags/v1"
        visible.lines().first() shouldBe "https://github.com/org/repo/"
        wrapped shouldContain "\u001B]8;;https://example.com/a\u001B\\"
        wrapStyled("\u001B[1mshort\u001B[0m", 30) shouldBe "\u001B[1mshort\u001B[0m"
        wrapStyled("a b\nc", 1) shouldBe "a\nb\nc"
    }

    @Test
    fun `a styled key-value value collapses runs of spaces like a plain one`() {
        val view = ReportView(Terminal(ansiLevel = AnsiLevel.TRUECOLOR, width = 80, height = 40, interactive = false))
        view.keyValues(listOf("Used" to "\u001B[32m███\u001B[39m  3.0 GiB of 10.0 GiB"))
        plain(view.text()) shouldContain "███ 3.0 GiB of 10.0 GiB"
    }
}
