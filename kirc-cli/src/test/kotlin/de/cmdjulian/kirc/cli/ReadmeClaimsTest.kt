package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** The README's "Why kirc?" table promises transports per command; each promised command accepts each transport. */
class ReadmeClaimsTest {
    private val readme: String = Files.readString(Path.of(System.getProperty("kirc.readme", "../README.md")))

    @Test
    fun `the commands the README lists across transports accept every one of them`(@TempDir dir: Path): Unit = runBlocking {
        val row = readme.lines().single { it.startsWith("| **`skopeo`** |") }
        // "`a`, `b` across `x:`, `y:`, and `z:`" - every clause names commands, then the transports they work across
        val clauses = row.split(';', '|').filter { " across " in it }
        val claims = clauses.map { clause ->
            val (commands, transports) = clause.split(" across ", limit = 2).map { part ->
                Regex("`([^`]+)`").findAll(part).map { it.groupValues[1] }.toList()
            }
            commands to transports
        }
        claims.flatMap { it.first } shouldContain "copy"

        val commands = mapOf<String, (String) -> Pair<CoreSuspendingCliktCommand, List<String>>>(
            "inspect" to { target -> InspectCommand() to listOf(target) },
            "delete" to { target -> DeleteCommand() to listOf("--dry-run", target) },
        )
        for ((names, transports) in claims) {
            for (name in names) {
                val command = commands[name] ?: continue
                for (transport in transports.filter { it != "docker://" }) {
                    val target = when (transport) {
                        "docker-daemon:" -> "docker-daemon:app:v1"
                        "oci-archive:", "docker-archive:" -> "$transport${dir.resolve("missing.tar")}"
                        else -> "$transport${dir.resolve("missing")}"
                    }
                    val (instance, args) = command(target)
                    val message = try {
                        quietly { instance.parse(args) }
                        ""
                    } catch (e: UsageError) {
                        e.message.orEmpty()
                    } catch (_: Exception) {
                        // any other failure (a missing file) means the transport itself was accepted
                        ""
                    }
                    withClue("README: `$name` across `$transport`") { message shouldNotContain "supports" }
                }
            }
        }
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        val prev = System.out
        try {
            System.setOut(PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8))
            block()
        } finally {
            System.setOut(prev)
        }
    }
}
