package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** A pass whose decompressor cannot be constructed must not leave the archive file open. */
class TarContentPassLeakTest {
    private fun openDescriptorsOf(file: Path): List<Path> {
        val target = file.toRealPath()
        return Files.list(Paths.get("/proc/self/fd")).use { fds ->
            fds.toList().mapNotNull { fd -> runCatching { Files.readSymbolicLink(fd) }.getOrNull() }.filter { it == target }
        }
    }

    @Test
    fun `opening a gzip archive with a truncated header closes the file`(@TempDir dir: Path) {
        assumeTrue(Files.isDirectory(Paths.get("/proc/self/fd")), "needs /proc/self/fd (Linux)")
        // gzip magic, method deflate, flags, then cut: GZIPInputStream's constructor fails reading the header
        val file = Files.write(dir.resolve("img.tar.gz"), byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 0x00))

        shouldThrow<CorruptArchiveException> { ImageArchive.open(file) }

        openDescriptorsOf(file).shouldBeEmpty()
    }
}
