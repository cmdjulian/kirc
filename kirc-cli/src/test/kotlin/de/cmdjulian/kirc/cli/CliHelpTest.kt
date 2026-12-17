package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.core.BaseCliktCommand
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

class CliHelpTest {
    @Test
    fun `kirc --help lists the commands alphabetically`() {
        val names = KircCli().registeredSubcommands().map { it.commandName }
        names shouldBe names.sorted()
    }

    @Test
    fun `every command takes -q and --quiet after its name`() {
        fun missing(command: BaseCliktCommand<*>, path: String): List<String> {
            val here = if (command.registeredOptions().any { "--quiet" in it.names && "-q" in it.names }) emptyList() else listOf(path)
            return here + command.registeredSubcommands().filter { it.commandName != "completion" }
                .flatMap { missing(it, "$path ${it.commandName}") }
        }
        missing(KircCli(), "kirc") shouldBe emptyList()
    }

    @Test
    fun `the tables in the command help render as tables, not as raw Markdown`(): Unit = runBlocking {
        for (command in listOf("inspect", "dive", "copy")) {
            val help = help(command)

            help shouldContain "Locations"
            // a valid Markdown table is drawn with box characters; an invalid one prints its source pipes
            help shouldNotContain "|---"
            help shouldNotContain "| Prefix / Syntax |"
        }
        help("diff") shouldNotContain "|---"
        help("delete") shouldNotContain "|---"
        help("sync") shouldNotContain "|---"
        help("ls") shouldNotContain "|---"
    }

    @Test
    fun `every command reading images lists the same locations, inspect all it supports`(): Unit = runBlocking {
        val inspect = help("inspect")
        for (prefix in listOf("docker://", "oci:", "archive:", "docker-archive:", "docker-daemon:")) inspect shouldContain prefix
        // one shared table: the content commands spell the rows alike
        val row = "Local Docker daemon"
        for (command in listOf("scan", "dive", "copy", "delete")) help(command) shouldContain row
        help("dive") shouldContain "dir:"
    }

    @Test
    fun `examples wrap between words at any width and are never cut`() {
        val block = epilogBlocks(KIRC_EXAMPLES).filterIsInstance<EpilogBlock.Examples>().single()
        val artifact = epilogBlocks(ARTIFACT_EXAMPLES)
            .filterIsInstance<EpilogBlock.Examples>().single()
        // a command continued with \ is one example
        artifact.entries.map { it.first } shouldContain
            "kirc artifact push --subject ghcr.io/org/app:1.0 ghcr.io/org/app sbom.json:application/spdx+json"
        for (width in listOf(40, 80, 200)) {
            for (examples in listOf(block, artifact)) {
                val text = examplesText(examples, width)
                text.lines().forEach { it.length shouldBeLessThanOrEqual width }
                // every example is there in full, only broken between words, after a / or after a -
                val joined = text.filterNot { it.isWhitespace() }
                for ((command, description) in examples.entries) {
                    joined shouldContain command.filterNot { it.isWhitespace() }
                    joined shouldContain description.filterNot { it.isWhitespace() }
                }
            }
        }
        examplesText(block, 120).lines()[1] shouldBe "  kirc inspect alpine:3.21              manifest, config, layers"
    }

    @Test
    fun `epilog tables keep their example column whole and wrap the others`() {
        val table = epilogBlocks(CONTENT_LOCATIONS_EPILOG).filterIsInstance<EpilogBlock.Table>().single()
        table.columns.map { it.header } shouldBe listOf("Prefix / Syntax", "Target", "Example")
        table.columns.map { it.whole } shouldBe listOf(false, false, true)
        table.rows.map { it.last() } shouldContain "docker-daemon:alpine:3.21"
        val rendered = Terminal(width = 80, ansiLevel = AnsiLevel.NONE).render(fittedTable(table.columns, table.rows, null, 80))
        rendered.lines().forEach { it.trimEnd().length shouldBeLessThanOrEqual 80 }
        rendered shouldContain "docker-daemon:alpine:3.21"
        rendered shouldContain "oci-archive:alpine.tar"
    }

    @Test
    fun `inspect --referrers help promises only the OCI referrers it lists`(): Unit = runBlocking {
        // BuildKit attestations are entries of the image index, not referrers: --referrers never lists them
        val referrers = help("inspect").substringAfter("--referrers").substringBefore("\n  -")
        referrers shouldContain "referrers"
        referrers shouldNotContain "BuildKit"
    }

    @Test
    fun `kirc --help documents KIRC_CONFIG under Environment`(): Unit = runBlocking {
        val rootHelp = help()
        rootHelp shouldContain "Environment:"
        rootHelp shouldContain "KIRC_CONFIG"
        rootHelp shouldContain "config.json"
    }

    private suspend fun help(vararg args: String): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val prev = System.out
        val code = try {
            System.setOut(PrintStream(out, true, StandardCharsets.UTF_8))
            runCli(arrayOf(*args, "--help"), PrintStream(err, true, StandardCharsets.UTF_8))
        } finally {
            System.setOut(prev)
        }
        code shouldBe 0
        return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8)
    }

    @Test
    fun `a usage error a command raises while it runs shows that command's usage, a failure none`() {
        val badReference = runKirc("inspect", "localhost:1/app:bad!tag")
        badReference.status shouldBe 2
        badReference.stderr shouldContain "Usage: kirc inspect"
        badReference.stderr shouldNotContain "Usage: kirc [<options>]"

        val missing = runKirc("inspect", "/nonexistent/archive.tar")
        missing.status shouldBe 1
        missing.stderr shouldNotContain "Usage:"
        missing.stderr shouldContain "docker://"
    }
}
