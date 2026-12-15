package de.cmdjulian.kirc.cli

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledInNativeImage
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs [ProgressRendererTtyMain] in a pseudo terminal (util-linux `script`), so [ProgressRenderer]'s defaults see a real
 * terminal on stdin and stdout, while stderr, where progress goes, is a terminal or a redirected file.
 */
class ProgressRendererTtyTest {
    @Test
    @DisabledInNativeImage // starts a JVM with the test classpath
    fun `progress written to a redirected stderr is plain although stdin and stdout are a terminal`(@TempDir dir: Path) {
        val log = dir.resolve("progress.log")

        runInTerminal("exec ${javaCommand()} 2>'$log'")

        val text = Files.readString(log)
        text shouldNotContain "\u001B"
        text shouldContain "  aaaaaaaaaaaa: done (1023.0 MiB)"
        text shouldContain "1 manifests, 3 blobs"
    }

    @Test
    @DisabledInNativeImage // starts a JVM with the test classpath
    fun `live progress lines are clipped to a narrow terminal so redraws do not wrap`() {
        val output = runInTerminal("stty cols 40 rows 24; exec ${javaCommand()}")

        output shouldContain "\u001B[?25l"
        val rows = liveRows(output)
        rows.filter { it.codePointCount(0, it.length) >= 40 } shouldBe emptyList()
        rows.any { it.startsWith("  aaaaaaaaaaaa: Download") } shouldBe true
    }

    @Test
    @DisabledInNativeImage // starts a JVM with the test classpath
    fun `live progress lines are clipped to the terminal of stderr when stdin is not a terminal`() {
        // stdin redirected as in `kirc copy - reg/x < image.tar`: the width must come from stderr, where progress goes
        val output = runInTerminal("stty cols 40 rows 24; exec ${javaCommand()} </dev/null")

        output shouldContain "\u001B[?25l"
        liveRows(output).filter { it.codePointCount(0, it.length) >= 40 } shouldBe emptyList()
    }

    /** The lines of [output] without ANSI sequences, but the summary (printed once, never redrawn, may wrap). */
    private fun liveRows(output: String): List<String> = output
        .replace(Regex("\u001B\\[[?0-9;]*[A-Za-z]"), "")
        .split('\n')
        .map { it.replace("\r", "") }
        .filterNot { "manifests" in it }

    @Test
    fun `stderr captured by the test runner is not a terminal`() {
        isStderrTerminal() shouldBe false
    }

    private fun javaCommand(): String = PseudoTerminal.javaCommand(ProgressRendererTtyMain::class.java)

    private fun runInTerminal(command: String): String = PseudoTerminal.run(command)
}
