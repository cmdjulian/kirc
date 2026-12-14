package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

class CommandBehaviourTest {
    @Test
    fun `tag of a digest reference names the new tag and its digest once`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val source = "${registry.authority}/app@$digest"

            val text = captureStdout { TagCommand().parse(listOf("--insecure", source, "v2")) }
            text shouldBe "${registry.authority}/app:v2@$digest"

            val json = captureStdout { TagCommand().parse(listOf("--json", "--insecure", source, "v3")) }
            val receipt = CliJson.decodeFromString(TagOutput.serializer(), json)
            receipt.destination shouldBe "${registry.authority}/app:v3"
            receipt.digest shouldBe digest.toString()

            val dryRun = captureStdout { TagCommand().parse(listOf("--dry-run", "--json", "${registry.authority}/app:v1@$digest", "v4")) }
            CliJson.decodeFromString(TagOutput.serializer(), dryRun).destination shouldBe "${registry.authority}/app:v4"
        }
    }

    @Test
    fun `list-tags after global options reports errors as JSON like it prints its output`(): Unit = runBlocking {
        isJsonRequested(arrayOf("-q", "list-tags", "ghcr.io/org/app"), GlobalCliConfig()).shouldBeTrue()
        isJsonRequested(arrayOf("--debug", "--no-input", "list-tags", "ghcr.io/org/app"), GlobalCliConfig()).shouldBeTrue()
        // a value named like the alias is no alias
        isJsonRequested(arrayOf("inspect", "list-tags"), GlobalCliConfig()).shouldBeFalse()

        val errBuf = ByteArrayOutputStream()
        val code = runCli(arrayOf("--no-input", "list-tags", "Invalid//Repo"), PrintStream(errBuf, true, StandardCharsets.UTF_8))
        code shouldBe 2
        val error = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf.toString(StandardCharsets.UTF_8).trim())
        error.error shouldBe "usage_error"
    }

    private suspend fun captureStdout(block: suspend () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
            block()
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8).trim()
    }
}
