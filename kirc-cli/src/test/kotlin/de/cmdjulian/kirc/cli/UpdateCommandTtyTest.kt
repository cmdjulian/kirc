package de.cmdjulian.kirc.cli

import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledInNativeImage
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Runs [UpdateCommandTtyMain] in a pseudo terminal, so `kirc update`'s progress default sees a real terminal. */
class UpdateCommandTtyTest {
    @Test
    @DisabledInNativeImage // starts a JVM with the test classpath
    fun `update progress written to a redirected stderr is plain although stdin and stdout are a terminal`(@TempDir dir: Path) {
        val log = dir.resolve("update.log")

        PseudoTerminal.run("exec ${PseudoTerminal.javaCommand(UpdateCommandTtyMain::class.java)} '$dir' 2>'$log'")

        val text = Files.readString(log)
        text shouldNotContain "\r"
        text shouldNotContain "\u001B"
        text shouldContain "  kirc.jar: done (256.0 KiB)"
    }

    @Test
    @DisabledInNativeImage // starts a JVM with the test classpath
    fun `update draws a live progress bar when only stderr is a terminal`(@TempDir dir: Path) {
        val output = PseudoTerminal.run("exec ${PseudoTerminal.javaCommand(UpdateCommandTtyMain::class.java)} '$dir' >/dev/null </dev/null")

        output shouldContain "\r\u001B[K  kirc.jar: done (256.0 KiB)"
    }
}
