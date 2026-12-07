package de.cmdjulian.kirc.samples.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class DiveErrorTest {
    @Test
    fun `analyzeOciLayout reports unknown tag as a usage error instead of IllegalStateException`(@TempDir dir: Path) {
        Files.writeString(dir.resolve("index.json"), """{"schemaVersion":2,"manifests":[]}""")

        val error = shouldThrow<IllegalArgumentException> {
            runBlocking { analyzeOciLayout("img", dir, "typo", null, 1) }
        }
        error.message shouldContain "no image named typo"
    }

    @Test
    fun `analyzeOciLayout reports empty index as a usage error instead of IllegalStateException`(@TempDir dir: Path) {
        Files.writeString(dir.resolve("index.json"), """{"schemaVersion":2,"manifests":[]}""")

        val error = shouldThrow<IllegalArgumentException> {
            runBlocking { analyzeOciLayout("img", dir, null, null, 1) }
        }
        error.message shouldContain "Empty index.json"
    }
}
