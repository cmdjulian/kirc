package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalRecorder
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class VersionCommandTest {
    @Test
    fun `version command renders aligned fire banner`() {
        val banner = renderVersionBanner("2.0.0", "GraalVM Native (25.0.4 · linux/amd64)")

        banner shouldContain "Version"
        banner shouldContain "2.0.0"
        banner shouldContain "Runtime"
        banner shouldContain "GraalVM Native (25.0.4 · linux/amd64)"
        banner shouldContain "Specs"
        banner shouldContain "OCI Distribution 1.1"
    }

    @Test
    fun `detectRuntimeInfo includes JVM or GraalVM and architecture`() {
        val info = detectRuntimeInfo()

        info shouldContain System.getProperty("os.arch")
        info shouldContain System.getProperty("java.version")
    }

    @Test
    fun `version command supports text, interactive banner, and json output`(): Unit = runBlocking {
        val recorder = TerminalRecorder(ansiLevel = AnsiLevel.NONE, outputInteractive = true)
        val interactiveCli = KircCli().apply {
            context { terminal = Terminal(terminalInterface = recorder) }
        }
        interactiveCli.parse(listOf("version"))
        val interactiveOut = recorder.output()
        interactiveOut shouldContain "Version"
        interactiveOut shouldContain CliVersion.VERSION
        interactiveOut shouldContain "Runtime"
        interactiveOut shouldContain "Specs"

        val origOut = System.out
        try {
            val plainBuf = ByteArrayOutputStream()
            System.setOut(PrintStream(plainBuf))
            val plainRecorder = TerminalRecorder(ansiLevel = AnsiLevel.NONE, outputInteractive = false)
            KircCli().apply {
                context { terminal = Terminal(terminalInterface = plainRecorder) }
            }.parse(listOf("version"))
            plainBuf.toString() shouldContain "kirc version ${CliVersion.VERSION}"

            val jsonBuf = ByteArrayOutputStream()
            System.setOut(PrintStream(jsonBuf))
            KircCli().parse(listOf("version", "--output-format", "json"))
            jsonBuf.toString() shouldContain "\"version\""
        } finally {
            System.setOut(origOut)
        }
    }
}
