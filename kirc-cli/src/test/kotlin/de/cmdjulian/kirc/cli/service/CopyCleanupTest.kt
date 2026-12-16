package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.writeTestLayout
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CopyCleanupTest {
    @Test
    fun `a failed copy removes the layout it created`(@TempDir dir: Path): Unit = runBlocking {
        val source = brokenLayout(dir)
        val destination = dir.resolve("copy")
        shouldThrowAny { CopyOperation().copy(CopyRequest(source = "oci:$source", destination = "oci:$destination")) }
        Files.exists(destination).shouldBeFalse()
    }

    @Test
    fun `a failed copy keeps a layout that existed before`(@TempDir dir: Path): Unit = runBlocking {
        val source = brokenLayout(dir)
        val destination = Files.createDirectories(dir.resolve("existing"))
        Files.writeString(destination.resolve("keep.txt"), "mine")
        shouldThrowAny { CopyOperation().copy(CopyRequest(source = "oci:$source", destination = "oci:$destination")) }
        Files.exists(destination.resolve("keep.txt")).shouldBeTrue()
    }

    @Test
    fun `a successful copy keeps its layout`(@TempDir dir: Path): Unit = runBlocking {
        val source = writeTestLayout(dir.resolve("src"))
        val destination = dir.resolve("copy")
        CopyOperation().copy(CopyRequest(source = "oci:$source", destination = "oci:$destination"))
        Files.exists(destination.resolve("index.json")).shouldBeTrue()
    }

    /** A layout whose layer blob is missing, so a copy fails after it started writing. */
    private fun brokenLayout(dir: Path): Path {
        val layout = writeTestLayout(dir.resolve("src"))
        val blobs = layout.resolve("blobs/sha256")
        val largest = Files.list(blobs).use { files -> files.toList().first { Files.size(it) > 1024 } }
        Files.delete(largest)
        return layout
    }
}
