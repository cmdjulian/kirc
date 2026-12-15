package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Path

/**
 * V121: the decoder supports zstd windows of at most 8 MiB in compressed blocks. A frame announcing more (what
 * `zstd --long` or `--ultra` writes) must fail with a clear message, not as a corrupt archive.
 */
class ZstdLargeWindowTest {
    private val image = ImageBuilder.image(Platform("linux", "amd64"))
    private val tar = ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1")))

    /** [bytes] compressed with zstd, the first frame's header rewritten to a window of 2^[windowLog] bytes. */
    private fun withWindow(bytes: ByteArray, windowLog: Int): ByteArray {
        val frame = ArchiveBuilder.compress(bytes, Compression.ZSTD)
        val descriptor = frame[4].toInt() and 0xff
        val singleSegment = descriptor and 0x20 != 0
        val contentSize = when (descriptor ushr 6) {
            0 -> if (singleSegment) 1 else 0
            1 -> 2
            2 -> 4
            else -> 8
        }
        val headerSize = 5 + (if (singleSegment) 0 else 1) + intArrayOf(0, 1, 2, 4)[descriptor and 3] + contentSize
        val header = frame.copyOf(4) + byteArrayOf((descriptor and 0x04).toByte(), ((windowLog - 10) shl 3).toByte())
        return header + frame.copyOfRange(headerSize, frame.size)
    }

    @Test
    fun `a window of 8 MiB is decoded`() {
        Compression.ZSTD.decompress(ByteArrayInputStream(withWindow(tar, 23)), Compression.DEFAULT_MAX_ZSTD_WINDOW).readAllBytes() shouldBe
            tar
    }

    @Test
    fun `a 16 MiB window archive stream fails with an unsupported window message`() {
        val error = shouldThrow<CorruptArchiveException> {
            ImageArchive.open(ByteArrayInputStream(withWindow(tar, 24))).use { it.verify() }
        }

        error.message shouldContain "zstd window of 16 MiB is not supported"
        error.message shouldContain "at most 8 MiB"
    }

    @Test
    fun `a 16 MiB window archive file fails with an unsupported window message`(@TempDir dir: Path) {
        val path = ArchiveBuilder.write(dir, "app.tar.zst", withWindow(tar, 24))

        val error = shouldThrow<CorruptArchiveException> { ImageArchive.open(path).use { it.verify() } }

        error.message shouldContain "zstd window of 16 MiB is not supported"
    }
}
