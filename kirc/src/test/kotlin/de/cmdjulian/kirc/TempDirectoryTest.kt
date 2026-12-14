package de.cmdjulian.kirc

import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * The tests check that no spool file (`kirc-archive-*`, `kirc-export-*`) is left in the temporary directory. Other test
 * JVMs (test and agentTest of one module, parallel tasks, other builds on the machine) would create theirs in a shared
 * one, so every test task has a temporary directory of its own: `kirc-test-<checkout>/<project>/<task>`.
 */
class TempDirectoryTest {
    @Test
    fun `the tests have a temporary directory of their own`() {
        val directory = tempFileDirectory.toAbsolutePath()
        directory.fileName.toString() shouldBeIn setOf("test", "agentTest", "nativeTest")
        directory.parent.fileName.toString() shouldBe "kirc"
        directory.parent.parent.fileName.toString() shouldStartWith "kirc-test-"
        Files.isDirectory(directory) shouldBe true
    }
}
