package de.cmdjulian.kirc.cli

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

/** Captured output is no terminal, so the tables render at Mordant's default width of 80 columns, as in a pipe. */
class CliTablesWidthTest {
    @Test
    fun `the tags table keeps every column and the full short digest when a tag is long`() {
        val digest = "sha256:" + "bc2148".repeat(10) + "abcd"
        val rows = listOf(
            TagRow(
                "3.21", digest, "linux/amd64, linux/arm/v6, linux/arm/v7, linux/arm64/v8", 4_000_000, 1, "2025-01-08T12:00:00Z",
                emptyMap(), emptyMap(), emptyList(),
            ),
            TagRow("sha256-" + "e".repeat(64), digest, "unknown/unknown", 900, 1, "", emptyMap(), emptyMap(), emptyList()),
        )
        val out = capture { CliTables.renderTagsTable("127.0.0.1:5000/clim/alpine", rows, wide = false, totalTags = 2) }

        out shouldContain "Size"
        out shouldContain "Layers"
        out shouldContain "3.21"
        out shouldContain digest.removePrefix("sha256:").take(12)
        out shouldContain "3.8 MiB"
    }

    @Test
    fun `the catalog table shows repository names in full and keeps every wide column`() {
        val rows = listOf(
            CatalogRow(1, "clim/alpine", 2, listOf("3.21", "latest"), "", "", null, ""),
            CatalogRow(2, "clim/alpine2", 1, listOf("sha256-" + "e".repeat(64)), "", "", null, ""),
        )
        val out = capture { CliTables.renderCatalogTable("127.0.0.1:5000", rows, wide = false, totalRepos = 2) }
        val wide = capture { CliTables.renderCatalogTable("127.0.0.1:5000", rows, wide = true, totalRepos = 2) }

        out shouldContain "clim/alpine "
        out shouldContain "clim/alpine2"
        wide shouldContain "Latest Digest"
        wide shouldContain "Platforms"
        wide shouldContain "Size"
        wide shouldContain "Created"
    }

    @Test
    fun `columns that need at most an equal share keep their width, the others share the rest`() {
        // 2 whole columns (3 + 4), 40 for the others: 5 fits, 30 and 50 share the remaining 35
        fitColumnWidths(listOf(3, 30, 4, 5, 50), whole = setOf(0, 2), secondary = emptySet(), available = 47) shouldBe
            listOf(3, 17, 4, 5, 18)
        // a secondary column gets what the others leave, at least the minimum
        fitColumnWidths(listOf(10, 30), whole = emptySet(), secondary = setOf(1), available = 20) shouldBe listOf(10, 10)
        fitColumnWidths(listOf(30, 30), whole = emptySet(), secondary = setOf(1), available = 20) shouldBe listOf(14, 6)
        // whole columns wider than the table: the others still get the minimum
        fitColumnWidths(listOf(50, 30), whole = setOf(0), secondary = emptySet(), available = 40) shouldBe listOf(50, 6)
    }

    @Test
    fun `output that is no terminal follows a positive COLUMNS`() {
        columnsWidth { if (it == "COLUMNS") " 200 " else null } shouldBe 200
        columnsWidth { null } shouldBe null
        columnsWidth { "0" } shouldBe null
        columnsWidth { "wide" } shouldBe null
    }

    private fun capture(block: () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
            block()
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8)
    }
}
