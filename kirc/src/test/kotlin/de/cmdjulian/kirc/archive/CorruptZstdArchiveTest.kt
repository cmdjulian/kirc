package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.CorruptZstd
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Path

/** A zstd archive whose compressed bytes are corrupt is a malformed archive, not a raw decoder error. */
class CorruptZstdArchiveTest {
    private fun corruptZstdArchive(): ByteArray {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val bytes = ArchiveBuilder.compress(ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1"))), Compression.ZSTD)
        // flip one byte in the middle of the compressed data, like bit rot in `docker save app | zstd > app.tar.zst`
        val middle = bytes.size / 2
        bytes[middle] = (bytes[middle].toInt() xor 0xff).toByte()
        return bytes
    }

    @Test
    fun `a corrupt zstd archive file throws CorruptArchiveException`(@TempDir dir: Path) {
        val path = ArchiveBuilder.write(dir, "app.tar.zst", corruptZstdArchive())
        shouldThrow<CorruptArchiveException> { ImageArchive.open(path).use { it.verify() } }
    }

    @Test
    fun `a corrupt zstd archive stream throws CorruptArchiveException`() {
        shouldThrow<CorruptArchiveException> { ImageArchive.open(ByteArrayInputStream(corruptZstdArchive())).use { it.verify() } }
    }

    @Test
    fun `zstd data the decoder rejects with an index error is a corrupt archive file`(@TempDir dir: Path) {
        // W49: the decoder's ArrayIndexOutOfBoundsException escaped the archive indexing unmapped
        val path = ArchiveBuilder.write(dir, "app.tar.zst", CorruptZstd.huffmanTable)
        shouldThrow<CorruptArchiveException> { ImageArchive.open(path).use { it.verify() } }
    }

    @Test
    fun `zstd data the decoder rejects with an index error is a corrupt archive stream`() {
        shouldThrow<CorruptArchiveException> { ImageArchive.open(ByteArrayInputStream(CorruptZstd.huffmanTable)).use { it.verify() } }
    }
}
