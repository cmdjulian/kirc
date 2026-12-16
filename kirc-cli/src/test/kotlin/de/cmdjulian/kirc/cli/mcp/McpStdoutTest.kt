package de.cmdjulian.kirc.cli.mcp

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.cli.McpCommand
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/**
 * stdout is the MCP protocol channel: while `kirc mcp` serves a tool call that would show progress on the CLI, and
 * while anything else in the process prints to `System.out`, every line on the process's stdout must be JSON-RPC.
 */
@Timeout(120)
class McpStdoutTest {
    /** Forwards to [target] and keeps a copy of everything written. */
    private class Tee(private val target: OutputStream) : OutputStream() {
        val copy = ByteArrayOutputStream()

        @Synchronized
        override fun write(b: Int) {
            copy.write(b)
            target.write(b)
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            copy.write(b, off, len)
            target.write(b, off, len)
        }

        override fun flush() = target.flush()
    }

    @Test
    fun `stdout carries only JSON-RPC during a tool call with progress`(@TempDir dir: Path) {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            McpTestClient().use { client ->
                val stdout = Tee(client.serverOutput)
                val stderr = ByteArrayOutputStream()
                val previousOut = System.out
                val previousErr = System.err
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                System.setOut(PrintStream(stdout, true, StandardCharsets.UTF_8))
                System.setErr(PrintStream(stderr, true, StandardCharsets.UTF_8))
                try {
                    // the command as `kirc mcp` runs it, reading the client's pipe instead of System.in
                    val job = scope.launch { McpCommand(input = { client.serverInput }).parse(emptyList()) }
                    client.initialize()
                    // anything printing to System.out while the server runs lands on stderr
                    println("stray line from somewhere in the process")
                    val copied = client.callTool(
                        "copy",
                        buildJsonObject {
                            put("source", "${registry.authority}/app:1")
                            put("destination", "oci:${dir.resolve("layout")}:v1")
                        },
                        progressToken = "p",
                    )
                    withClue(copied.text) { copied.isError.shouldBeFalse() }
                    client.closeInput()
                    runBlocking { job.join() }
                } finally {
                    System.setOut(previousOut)
                    System.setErr(previousErr)
                    scope.cancel()
                }

                val lines = stdout.copy.toString(StandardCharsets.UTF_8).lines().filter { it.isNotEmpty() }
                lines.shouldNotBeEmpty()
                for (line in lines) {
                    withClue("not JSON-RPC on stdout: $line") {
                        Json.parseToJsonElement(line).jsonObject["jsonrpc"].toString() shouldBe "\"2.0\""
                    }
                }
                lines.any { it.contains("notifications/progress") } shouldBe true
                val err = stderr.toString(StandardCharsets.UTF_8)
                err shouldContain "stray line from somewhere in the process"
                lines.joinToString("\n") shouldNotContain "stray line"
            }
        }
    }
}
