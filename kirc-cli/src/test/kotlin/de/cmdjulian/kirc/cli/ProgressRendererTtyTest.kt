package de.cmdjulian.kirc.cli

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledInNativeImage
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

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
        val rows = output
            .replace(Regex("\u001B\\[[?0-9;]*[A-Za-z]"), "")
            .split('\n')
            .map { it.replace("\r", "") }
            // the summary is printed once below the live area and never redrawn, so wrapping it is harmless
            .filterNot { "manifests" in it }
        rows.filter { it.codePointCount(0, it.length) >= 40 } shouldBe emptyList()
        rows.any { it.startsWith("  aaaaaaaaaaaa: Download") } shouldBe true
    }

    @Test
    fun `stderr captured by the test runner is not a terminal`() {
        isStderrTerminal() shouldBe false
    }

    private fun javaCommand(): String {
        val java = ProcessHandle.current().info().command().orElse("java")
        return "'$java' --enable-native-access=ALL-UNNAMED ${ProgressRendererTtyMain::class.java.name}"
    }

    /** Runs [command] with `sh` in a pseudo terminal and returns what it wrote to the terminal. */
    private fun runInTerminal(command: String): String {
        assumeTrue(File("/proc/self/fd").isDirectory, "needs Linux")
        assumeTrue(hasScript(), "needs util-linux script")
        val process = ProcessBuilder("script", "-qec", command, "/dev/null")
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectErrorStream(true)
            .also { it.environment()["CLASSPATH"] = System.getProperty("java.class.path") }
            .start()
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        process.waitFor(1, TimeUnit.MINUTES) shouldBe true
        process.exitValue() shouldBe 0
        return output
    }

    private fun hasScript(): Boolean = runCatching {
        val probe = ProcessBuilder("script", "--version").redirectErrorStream(true).start()
        probe.inputStream.readAllBytes()
        probe.waitFor(1, TimeUnit.MINUTES) && probe.exitValue() == 0
    }.getOrDefault(false)
}
