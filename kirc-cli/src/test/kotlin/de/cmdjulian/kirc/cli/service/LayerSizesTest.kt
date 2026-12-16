package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.gzip
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.random.Random

class LayerSizesTest {
    private fun layer(type: String, size: Long, annotations: Map<String, String> = emptyMap()) =
        Descriptor(type, Digest.of(ByteArray(0)), size, annotations = annotations)

    private fun estimate(layer: Descriptor, blob: ByteArray): Long? = estimateUncompressedSize(
        layer,
        tail = { blob.copyOfRange(blob.size - it, blob.size) },
        head = { blob.copyOf(it) },
    )

    @Test
    fun `a gzip layer's size is its ISIZE trailer`() {
        val content = "hello world ".repeat(10_000).encodeToByteArray()
        val blob = gzip(content)
        estimate(layer("application/vnd.oci.image.layer.v1.tar+gzip", blob.size.toLong()), blob) shouldBe content.size.toLong()
        estimate(layer("application/vnd.docker.image.rootfs.diff.tar.gzip", blob.size.toLong()), blob) shouldBe content.size.toLong()
    }

    @Test
    fun `incompressible gzip content is not mistaken for a wrapped size`() {
        val content = Random(1).nextBytes(300_000)
        val blob = gzip(content)
        (blob.size > content.size) shouldBe true
        gzipSize(blob.size.toLong(), blob.copyOfRange(blob.size - 4, blob.size)) shouldBe content.size.toLong()
    }

    @Test
    fun `a gzip layer above 4 GiB has its wrapped ISIZE corrected`() {
        val trailer = byteArrayOf(0x10, 0, 0, 0) // 16 modulo 2^32
        gzipSize(5L shl 30, trailer) shouldBe (1L shl 32) * 2 + 16
    }

    @Test
    fun `a small ISIZE of a small multi-member gzip layer is no wrapped size`() {
        // apko: 486444 bytes of blob, the last member holding 189440 bytes; 4 GiB more is beyond any deflate ratio
        gzipSize(486_444, byteArrayOf(0x00, 0xE4.toByte(), 0x02, 0x00)).shouldBeNull()
    }

    @Test
    fun `eStargz and zstd chunked layers have no single size`() {
        val blob = gzip("x".encodeToByteArray())
        estimate(
            layer(
                "application/vnd.oci.image.layer.v1.tar+gzip",
                blob.size.toLong(),
                mapOf("containerd.io/snapshot/stargz/toc.digest" to "sha256:1"),
            ),
            blob,
        ).shouldBeNull()
        estimate(
            layer("application/vnd.oci.image.layer.v1.tar+zstd", 10, mapOf("io.github.containers.zstd-chunked.manifest-checksum" to "x")),
            ByteArray(18),
        ).shouldBeNull()
    }

    @Test
    fun `a zstd frame header names the content size`() {
        val magic = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte())
        // single segment, 1 byte content size
        zstdFrameContentSize(magic + byteArrayOf(0x20, 42)) shouldBe 42L
        // 2 byte content size (+256), with window descriptor
        zstdFrameContentSize(magic + byteArrayOf(0x40, 0x00, 0x01, 0x00)) shouldBe 257L
        // 4 byte content size with a 1 byte dictionary id
        zstdFrameContentSize(magic + byteArrayOf(0x81.toByte(), 0x00, 0x07, 0x00, 0x00, 0x10, 0x00)) shouldBe 0x100000L
        // 8 byte content size, single segment
        zstdFrameContentSize(magic + byteArrayOf(0xE0.toByte(), 1, 0, 0, 0, 1, 0, 0, 0)) shouldBe (1L shl 32) + 1
        // no content size
        zstdFrameContentSize(magic + byteArrayOf(0x00, 0x00)).shouldBeNull()
        zstdFrameContentSize(byteArrayOf(1, 2, 3, 4, 5, 6)).shouldBeNull()
        zstdFrameContentSize(magic).shouldBeNull()
        estimate(layer("application/vnd.oci.image.layer.v1.tar+zstd", 100), magic + byteArrayOf(0x20, 42) + ByteArray(12)) shouldBe 42L
    }

    @Test
    fun `a plain tar is its blob size and unknown types have none`() {
        estimate(layer("application/vnd.oci.image.layer.v1.tar", 1234), ByteArray(0)) shouldBe 1234L
        estimate(layer("application/vnd.docker.image.rootfs.diff.tar", 99), ByteArray(0)) shouldBe 99L
        estimate(layer("application/vnd.example.artifact", 99), ByteArray(0)).shouldBeNull()
        gzipSize(10, ByteArray(2)).shouldBeNull()
    }
}
