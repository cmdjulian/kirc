package de.cmdjulian.kirc.cli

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
    fun `inspect --referrers help promises only the OCI referrers it lists`(): Unit = runBlocking {
        // BuildKit attestations are entries of the image index, not referrers: --referrers never lists them
        val referrers = help("inspect").substringAfter("--referrers").substringBefore("\n  -")
        referrers shouldContain "referrers"
        referrers shouldNotContain "BuildKit"
    }

    private suspend fun help(command: String): String {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val prev = System.out
        val code = try {
            System.setOut(PrintStream(out, true, StandardCharsets.UTF_8))
            runCli(arrayOf(command, "--help"), PrintStream(err, true, StandardCharsets.UTF_8))
        } finally {
            System.setOut(prev)
        }
        code shouldBe 0
        return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8)
    }
}
