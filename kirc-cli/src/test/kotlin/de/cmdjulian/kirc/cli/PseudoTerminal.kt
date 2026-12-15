package de.cmdjulian.kirc.cli

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs commands in a pseudo terminal (util-linux `script`), for tests of what the CLI does on a real terminal. */
internal object PseudoTerminal {
    /** The shell command that starts a JVM with the test classpath running the `main` of [mainClass]. */
    fun javaCommand(mainClass: Class<*>): String {
        val java = ProcessHandle.current().info().command().orElse("java")
        return "'$java' --enable-native-access=ALL-UNNAMED ${mainClass.name}"
    }

    /**
     * Runs [command] with `sh` in a pseudo terminal and returns what it wrote to the terminal. `COLUMNS` and `LINES` are
     * removed from the environment, so a width can only come from the terminal itself.
     */
    fun run(command: String): String {
        assumeTrue(File("/proc/self/fd").isDirectory, "needs Linux")
        assumeTrue(hasScript(), "needs util-linux script")
        val process = ProcessBuilder("script", "-qec", command, "/dev/null")
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectErrorStream(true)
            .also {
                it.environment()["CLASSPATH"] = System.getProperty("java.class.path")
                it.environment().remove("COLUMNS")
                it.environment().remove("LINES")
            }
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
