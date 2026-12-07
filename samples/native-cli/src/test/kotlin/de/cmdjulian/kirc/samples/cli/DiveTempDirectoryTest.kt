package de.cmdjulian.kirc.samples.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.paths.shouldExist
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class DiveTempDirectoryTest {
    private class RecordingHooks : ShutdownHooks {
        val added = ArrayList<Thread>()
        val removed = ArrayList<Thread>()

        override fun add(hook: Thread) {
            added += hook
        }

        override fun remove(hook: Thread) {
            removed += hook
        }
    }

    @Test
    fun `shutdown hook deletes the pulled image when the process is interrupted mid-pull`() {
        val hooks = RecordingHooks()
        runBlocking {
            // on SIGINT/SIGTERM only shutdown hooks run, never the finally block: the directory must be gone after the
            // hook alone, checked while the block is still running
            withDiveTempDirectory(hooks = hooks) { tempDir ->
                Files.createDirectories(tempDir.resolve("blobs/sha256"))
                Files.writeString(tempDir.resolve("blobs/sha256/abc"), "layer")
                hooks.added shouldHaveSize 1
                hooks.added.single().run()
                tempDir.shouldNotExist()
            }
        }
    }

    @Test
    fun `hook is removed and directory deleted after normal completion`() {
        val hooks = RecordingHooks()
        val dir = runBlocking {
            withDiveTempDirectory(hooks = hooks) { tempDir ->
                Files.writeString(tempDir.resolve("index.json"), "{}")
                tempDir.shouldExist()
                tempDir
            }
        }
        dir.shouldNotExist()
        hooks.added shouldHaveSize 1
        hooks.removed shouldBe hooks.added
    }

    @Test
    fun `cleanup failure does not mask the primary error`() {
        val hooks = RecordingHooks()
        val primary = IllegalStateException("analysis failed")
        val cleanupError = IOException("cannot delete")
        var dir: Path? = null
        val thrown = shouldThrow<IllegalStateException> {
            runBlocking {
                withDiveTempDirectory<Unit>(hooks = hooks, deleter = { throw cleanupError }) { tempDir ->
                    dir = tempDir
                    throw primary
                }
            }
        }
        dir?.let { Files.deleteIfExists(it) }
        thrown shouldBeSameInstanceAs primary
        thrown.suppressed.toList() shouldBe listOf(cleanupError)
        hooks.removed shouldBe hooks.added
    }

    @Test
    fun `cleanup failure after success does not fail the command`() {
        val hooks = RecordingHooks()
        var dir: Path? = null
        val result = runBlocking {
            withDiveTempDirectory(hooks = hooks, deleter = { throw IOException("cannot delete") }) { tempDir ->
                dir = tempDir
                42
            }
        }
        dir?.let { Files.deleteIfExists(it) }
        result shouldBe 42
        hooks.added shouldHaveSize 1
        hooks.removed shouldBe hooks.added
    }
}
