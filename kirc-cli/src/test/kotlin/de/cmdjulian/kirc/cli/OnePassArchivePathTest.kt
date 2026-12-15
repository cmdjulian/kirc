package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

/** `kirc dive <(docker save alpine)`: a pipe or device path is read once, like `-`. */
@DisabledOnOs(OS.WINDOWS)
class OnePassArchivePathTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a pipe or device source without an archive extension is an archive read once`() {
        val fifo = mkfifo()

        isOnePassPath(fifo) shouldBe true
        isOnePassPath(Path.of("/dev/null")) shouldBe true
        isOnePassPath(STDIN_STDOUT_PATH) shouldBe true
        parseImageLocation(fifo.toString()).shouldBeInstanceOf<ImageLocation.Archive>().path shouldBe fifo
        parseImageLocation("/dev/null").shouldBeInstanceOf<ImageLocation.Archive>()
    }

    @Test
    fun `a pipe or device destination is an archive written directly, not an OCI layout`() {
        val fifo = mkfifo()

        parseImageLocation(fifo.toString(), isDestination = true).shouldBeInstanceOf<ImageLocation.Archive>().path shouldBe fifo
        parseImageLocation("/dev/null", isDestination = true).shouldBeInstanceOf<ImageLocation.Archive>()
    }

    @Test
    fun `copy --json rejects an archive destination that is stdout`() {
        for (destination in listOf("archive:/dev/stdout", "/dev/stdout")) {
            shouldThrow<UsageError> {
                runBlocking { CopyCommand().parse(listOf("--json", "--dry-run", "registry.example/app:1", destination)) }
            }.message shouldContain "stdout"
        }
    }

    @Test
    fun `regular files, directories and missing paths are not read once`() {
        val file = Files.writeString(dir.resolve("image.tar"), "tar")

        isOnePassPath(file) shouldBe false
        isOnePassPath(dir) shouldBe false
        isOnePassPath(dir.resolve("missing.tar")) shouldBe false
    }

    @Test
    fun `openArchive streams a pipe and opens a regular file by path`() {
        val fifo = mkfifo()
        val writer = thread { Files.writeString(fifo, "piped archive") }

        openArchive(fifo, { String(it.readAllBytes()) }, { "by path" }) shouldBe "piped archive"
        writer.join()

        val file = Files.writeString(dir.resolve("image.tar"), "tar")
        openArchive(file, { "streamed" }, { "by path: ${it.fileName}" }) shouldBe "by path: image.tar"
    }

    private fun mkfifo(): Path {
        val fifo = dir.resolve("fifo")
        ProcessBuilder("mkfifo", fifo.toString()).inheritIO().start().waitFor() shouldBe 0
        return fifo
    }
}
