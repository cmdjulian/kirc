package de.cmdjulian.kirc.samples.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class DiveDeepPathTest {
    @Test
    fun `readTarEntries skips too deep entries and rejects too long ones`() {
        fun tarOf(vararg names: String): ByteArray {
            val baos = ByteArrayOutputStream()
            TarArchiveOutputStream(baos).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                for (name in names) {
                    tar.putArchiveEntry(TarArchiveEntry(name).apply { size = 0L })
                    tar.closeArchiveEntry()
                }
            }
            return baos.toByteArray()
        }
        val tooManyLevels = "c/".repeat(MAX_TAR_PATH_DEPTH) + "f"

        readTarEntries(ByteArrayInputStream(tarOf(tooManyLevels, "ok/file"))).map { it.path } shouldContainExactly
            listOf("ok/file")

        val deepName = "a/".repeat(30_000) + "f"
        shouldThrow<DiveLimitExceededException> {
            readTarEntries(ByteArrayInputStream(tarOf(deepName, "ok/file")))
        }.message shouldContain "--max-path-length"
    }

    @Test
    fun `recomputeDirSizes does not recurse per tree level`() {
        val root = TreeNode("/", "", isDir = true, size = 0L, mode = 0, uid = 0L, gid = 0L)
        var node = root
        repeat(20_000) { i ->
            val child = TreeNode("d$i", "d$i", isDir = true, size = 0L, mode = 0, uid = 0L, gid = 0L)
            node.children[child.name] = child
            node = child
        }
        node.children["f"] = TreeNode("f", "f", isDir = false, size = 7L, mode = 0, uid = 0L, gid = 0L)

        val failure = AtomicReference<Throwable?>()
        val result = AtomicLong(-1L)
        // Small explicit stack so a per-level recursion overflows deterministically.
        val worker = Thread(null, {
            try {
                result.set(root.recomputeDirSizes())
            } catch (t: Throwable) {
                failure.set(t)
            }
        }, "deep-tree", 256L * 1024L)
        worker.start()
        worker.join()

        failure.get().shouldBeNull()
        result.get() shouldBe 7L
        root.children.getValue("d0").size shouldBe 7L
    }
}
