package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.CorruptArchiveException
import io.airlift.compress.v3.zstd.ZstdJavaOutputStream
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.util.zip.GZIPOutputStream

class CompressionDecompressTest {
    private val content = "hello, layer".repeat(100).encodeToByteArray()

    @Test
    fun `detects gzip, zstd and no compression from the magic bytes`() {
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(content) } }.toByteArray()

        Compression.decompress(gzip.inputStream()).readAllBytes() shouldBe content
        Compression.decompress(zstd(content).inputStream()).readAllBytes() shouldBe content
        Compression.decompress(content.inputStream()).readAllBytes() shouldBe content
    }

    @Test
    fun `drops leading skippable zstd frames and reads streams without mark support`() {
        val skippable = byteArrayOf(0x5F, 0x2A, 0x4D, 0x18, 2, 0, 0, 0, 9, 9)
        val unmarkable = object : FilterInputStream((skippable + zstd(content)).inputStream()) {
            override fun markSupported() = false
        }

        Compression.decompress(unmarkable).readAllBytes() shouldBe content
    }

    @Test
    fun `rejects a zstd window above the limit and corrupt zstd data`() {
        val bigWindow = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x00, (21 shl 3).toByte(), 0x01, 0x00, 0x00)
        shouldThrow<CorruptArchiveException> { Compression.decompress(bigWindow.inputStream()).readAllBytes() }
        shouldThrow<CorruptArchiveException> {
            Compression.decompress(zstd(content).inputStream(), maxZstdWindow = 1024).readAllBytes()
        }

        // a 1 KiB window frame whose only block has the reserved block type 3
        val corrupt = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x00, 0x00, 0x07, 0x00, 0x00)
        shouldThrow<CorruptArchiveException> { Compression.decompress(corrupt.inputStream()).readAllBytes() }
        shouldThrow<CorruptArchiveException> { Compression.decompress(corrupt.inputStream()).read() }
        shouldThrow<IllegalArgumentException> { Compression.decompress(content.inputStream(), 0) }
    }

    @Test
    fun `corrupt zstd data the decoder rejects with an index error is a corrupt archive`() {
        // W49: the decoder's ArrayIndexOutOfBoundsException escaped, although corrupt zstd data promises CorruptArchiveException
        shouldThrow<CorruptArchiveException> { Compression.decompress(CorruptZstd.huffmanTable.inputStream()).readAllBytes() }
    }

    private fun zstd(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> ZstdJavaOutputStream(out).use { it.write(bytes) } }.toByteArray()
}
