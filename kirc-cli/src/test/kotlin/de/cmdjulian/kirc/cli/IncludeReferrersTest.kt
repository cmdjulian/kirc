package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** `--include-referrers` copies referrers between registries only; anywhere else it is refused, not ignored (W24). */
class IncludeReferrersTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `copy --include-referrers to an archive is a usage error`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val archive = dir.resolve("app.tar")

            shouldThrow<UsageError> {
                CopyCommand().parse(
                    listOf("-q", "--include-referrers", "--src-insecure", "${registry.authority}/app:v1", archive.toString()),
                )
            }.message shouldContain "--include-referrers"
            Files.exists(archive).shouldBeFalse()
        }
    }

    @Test
    fun `copy --include-referrers from a layout to a registry is a usage error`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val layout = dir.resolve("layout")
            CopyCommand().parse(listOf("-q", "--src-insecure", "${registry.authority}/app:v1", "oci:$layout"))

            shouldThrow<UsageError> {
                CopyCommand().parse(listOf("-q", "--include-referrers", "--dest-insecure", "oci:$layout", "${registry.authority}/copy:v1"))
            }.message shouldContain "--include-referrers"
        }
    }

    @Test
    fun `sync --include-referrers to oci layouts is a usage error`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val mirror = dir.resolve("mirror")

            shouldThrow<UsageError> {
                SyncCommand().parse(
                    listOf("-q", "--include-referrers", "--src-insecure", "--dest", "oci", "${registry.authority}/app", mirror.toString()),
                )
            }.message shouldContain "--include-referrers"
            Files.exists(mirror).shouldBeFalse()
        }
    }
}
