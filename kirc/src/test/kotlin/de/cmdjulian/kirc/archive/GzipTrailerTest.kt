package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** A gzip archive whose trailer (CRC32 and size) is cut or wrong must be corrupt, opened from a path as from a stream. */
class GzipTrailerTest {
    private val record = 10240

    /** An archive tar padded with a filler entry so that its length is an exact multiple of the 10240-byte record. */
    private fun alignedTar(): ByteArray {
        val entries = ArchiveBuilder.docker25(Saved(ImageBuilder.image(Platform("linux", "amd64")), "app:v1"))
        val plain = ArchiveBuilder.tar(entries)
        var extra = (record - plain.size % record) % record
        if (extra == 512) extra += record
        if (extra > 0) entries["pad.bin"] = ByteArray(extra - 512)
        return ArchiveBuilder.tar(entries).also { it.size % record shouldBe 0 }
    }

    private fun cases(): Map<String, ByteArray> {
        val gzip = ArchiveBuilder.compress(alignedTar(), Compression.GZIP)
        val badCrc = gzip.copyOf().also { it[it.size - 8] = (it[it.size - 8].toInt() xor 0xff).toByte() }
        return mapOf(
            "trailer cut" to gzip.copyOf(gzip.size - 8),
            "size cut" to gzip.copyOf(gzip.size - 4),
            "crc flipped" to badCrc,
        )
    }

    @Test
    fun `a broken gzip trailer is corrupt when read from a stream`() {
        for ((case, bytes) in cases()) {
            withClue(case) {
                shouldThrow<CorruptArchiveException> { ImageArchive.open(bytes.inputStream()).use { it.metadata() } }
            }
        }
    }

    @Test
    fun `a broken gzip trailer is corrupt when read from a path`(@TempDir dir: Path) {
        for ((case, bytes) in cases()) {
            withClue(case) {
                val file = ArchiveBuilder.write(dir, "${case.replace(' ', '-')}.tar.gz", bytes)
                shouldThrow<CorruptArchiveException> { ImageArchive.open(file).use { it.metadata() } }
            }
        }
    }
}
