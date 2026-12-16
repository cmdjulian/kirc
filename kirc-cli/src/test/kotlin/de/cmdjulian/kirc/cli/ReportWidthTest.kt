package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** Rulers, tables and key-value blocks of a report end at the same column: the terminal's, at most 120. */
class ReportWidthTest {
    private fun plain(text: String) = text.replace(Regex("\u001B\\[[0-9;]*m"), "")

    private fun terminal(width: Int) = Terminal(ansiLevel = AnsiLevel.NONE, width = width, height = 40, interactive = false)

    @Test
    fun `a report is as wide as the terminal, at most 120 columns`() {
        reportWidth(terminal(100)) shouldBe 100
        reportWidth(terminal(240)) shouldBe MAX_REPORT_WIDTH
        reportWidth(terminal(10)) shouldBe 42
        contentWidth(terminal(240)) shouldBe MAX_REPORT_WIDTH - 2
        plain(sectionTitleLine("Layers", terminal(240))).length shouldBe MAX_REPORT_WIDTH
        plain(sectionTitleLine("Layers", terminal(90))).length shouldBe 90
    }

    @Test
    fun `fixed column widths get the rest of the width on the last column`() {
        fillWidth(listOf(5, 10), 30) shouldContainExactly listOf(5, 25)
        fillWidth(listOf(5, 30), 30) shouldContainExactly listOf(5, 30)
        fillWidth(emptyList(), 30) shouldBe emptyList()
    }

    @Test
    fun `rulers, tables and key-value blocks of a wide terminal all end at column 120`() {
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
        rulers.map { it.length } shouldContainExactly listOf(MAX_REPORT_WIDTH, MAX_REPORT_WIDTH)
        // the rule under each table header spans the content width, after the indentation
        lines.filter { it.trimStart().startsWith("─") }.map { it.length } shouldContainExactly listOf(MAX_REPORT_WIDTH, MAX_REPORT_WIDTH)
        lines.all { it.length <= MAX_REPORT_WIDTH } shouldBe true
    }
}
