package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.image.Compression
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Indexing an uncompressed tar positions the file past the data of each entry instead of reading it: only headers
 * (PAX and GNU long names included) and the first bytes of each file are read, however large the entries are.
 */
class TarContentSeekIndexTest {
    @Test
    fun `indexing a large plain tar reads only headers and heads`(@TempDir dir: Path) {
        val file = dir.resolve("big.tar")
        val longName = "dir/" + "n".repeat(150) + "/file.json"
        writeTar(file) { tar ->
            entry(tar, "first.bin", BIG) { out -> repeat((BIG / CHUNK.size).toInt()) { out.write(CHUNK) } }
            entry(tar, longName, 7) { it.write("{\"a\":1}".encodeToByteArray()) }
            entry(tar, "odd.bin", BIG + 333) { out ->
                repeat((BIG / CHUNK.size).toInt()) { out.write(CHUNK) }
                out.write(ByteArray(333) { 7 })
            }
            entry(tar, "last.txt", 5) { it.write("hello".encodeToByteArray()) }
        }

        TarContent.open(file, Compression.NONE, ArchiveSettings.DEFAULT, deleteOnClose = false).use { content ->
            content.names.toList() shouldContainExactly listOf("first.bin", longName, "odd.bin", "last.txt")
            // 2 x 64 MiB of data were skipped; headers, padding and heads are a few KiB
            content.indexedBytes shouldBeLessThan 256L * 1024
            content.read(content.entry("last.txt")!!, 100, "file").decodeToString() shouldBe "hello"
            content.read(content.entry(longName)!!, 100, "file").decodeToString() shouldBe "{\"a\":1}"
            val odd = content.entry("odd.bin")!!
            odd.size shouldBe BIG + 333
            content.open(odd, BIG).use { it.readAllBytes() } shouldBe ByteArray(333) { 7 }
        }
    }

    @Test
    fun `a tar cut inside a skipped entry is still reported as truncated`(@TempDir dir: Path) {
        val file = dir.resolve("cut.tar")
        writeTar(file) { tar ->
            entry(tar, "a.bin", 4L * CHUNK.size) { out -> repeat(4) { out.write(CHUNK) } }
            entry(tar, "b.bin", 4L * CHUNK.size) { out -> repeat(4) { out.write(CHUNK) } }
        }
        // cut in the middle of b.bin's data
        FileChannel.open(file, StandardOpenOption.WRITE).use { it.truncate(512L + 4 * CHUNK.size + 512 + CHUNK.size) }

        shouldThrow<CorruptArchiveException> {
            TarContent.open(file, Compression.NONE, ArchiveSettings.DEFAULT, deleteOnClose = false).close()
        }.message shouldContain "truncated"
    }

    private fun writeTar(file: Path, block: (TarArchiveOutputStream) -> Unit) {
        TarArchiveOutputStream(Files.newOutputStream(file)).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            block(tar)
        }
    }

    private fun entry(tar: TarArchiveOutputStream, name: String, size: Long, write: (TarArchiveOutputStream) -> Unit) {
        val entry = TarArchiveEntry(name)
        entry.size = size
        tar.putArchiveEntry(entry)
        write(tar)
        tar.closeArchiveEntry()
    }

    private companion object {
        const val BIG = 64L shl 20
        val CHUNK = ByteArray(1 shl 20) { (it % 251).toByte() }
    }
}
