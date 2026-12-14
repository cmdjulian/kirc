package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.CorruptArchiveException
import io.airlift.compress.v3.zstd.ZstdJavaOutputStream
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class DiveLayerDecompressionTest {
    @Test
    fun `a zstd layer that starts with a skippable frame is decoded`() {
        val skippable = byteArrayOf(0x50, 0x2A, 0x4D, 0x18, 4, 0, 0, 0, 1, 2, 3, 4)
        val layer = skippable + zstd(tar("etc/hostname" to "dive"))

        val entries = decompressLayerStream(ByteArrayInputStream(layer)).use { readTarEntries(it, DiveLimits()) }

        entries.map { it.path } shouldBe listOf("etc/hostname")
    }

    @Test
    fun `a zstd layer announcing a huge window is rejected before the window is allocated`() {
        // frame header: magic, descriptor without single segment, window descriptor 2^31 bytes, then a raw block
        val header = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x00, (21 shl 3).toByte(), 0x01, 0x00, 0x00)

        shouldThrow<CorruptArchiveException> {
            decompressLayerStream(ByteArrayInputStream(header)).use { it.readAllBytes() }
        }
    }

    @Test
    fun `gzip and uncompressed layers are still read`() {
        val tar = tar("a.txt" to "a")
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(tar) } }.toByteArray()

        decompressLayerStream(ByteArrayInputStream(tar)).use { readTarEntries(it, DiveLimits()) }.map { it.path } shouldBe listOf("a.txt")
        decompressLayerStream(ByteArrayInputStream(gzip)).use { readTarEntries(it, DiveLimits()) }.map { it.path } shouldBe listOf("a.txt")
    }

    private fun zstd(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> ZstdJavaOutputStream(out).use { it.write(bytes) } }.toByteArray()

    private fun tar(vararg files: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        TarArchiveOutputStream(out).use { tar ->
            for ((name, content) in files) {
                val payload = content.encodeToByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).also { it.size = payload.size.toLong() })
                tar.write(payload)
                tar.closeArchiveEntry()
            }
        }
    }.toByteArray()
}
