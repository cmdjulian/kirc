package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayOutputStream
import java.nio.file.Path

/**
 * A GNU sparse entry (as `tar -S` writes it) stores fewer bytes in the archive than its real size. Entries after it
 * must still be found at their real file position: the offsets of an uncompressed archive must not be taken from the
 * expanded size of the sparse entry.
 */
class TarContentSparseEntryTest {
    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `entries after a GNU sparse entry are read at their real offset`(compression: Compression, @TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("base")))
        val tar = ArchiveBuilder.compress(sparseThen(ArchiveBuilder.oci(Saved(image, "app:v1"))), compression)

        ImageArchive.open(ArchiveBuilder.write(dir, "image.tar", tar)).use { archive ->
            archive.metadata().manifest.digest shouldBe image.digest
            archive.verify()
        }
        ImageArchive.open(tar.inputStream()).use { archive ->
            archive.metadata().manifest.digest shouldBe image.digest
            archive.verify()
        }
    }

    /** A tar of a PAX 0.1 GNU sparse file (512 bytes stored, 1 MiB real size) followed by [entries]. */
    private fun sparseThen(entries: Map<String, ByteArray>): ByteArray {
        val stored = 512
        val realSize = 1 shl 20
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            val pax = paxRecord("GNU.sparse.size", "$realSize") +
                paxRecord("GNU.sparse.numblocks", "1") +
                paxRecord("GNU.sparse.map", "${realSize - stored},$stored")
            val header = TarArchiveEntry("PaxHeaders/sparse.bin", TarArchiveEntry.LF_PAX_EXTENDED_HEADER_LC)
            header.size = pax.size.toLong()
            tar.putArchiveEntry(header)
            tar.write(pax)
            tar.closeArchiveEntry()

            val sparse = TarArchiveEntry("sparse.bin")
            sparse.size = stored.toLong()
            tar.putArchiveEntry(sparse)
            tar.write(ByteArray(stored) { 'x'.code.toByte() })
            tar.closeArchiveEntry()

            for ([name, bytes] in entries) {
                val entry = TarArchiveEntry(name)
                if (bytes !== ArchiveBuilder.DIRECTORY) entry.size = bytes.size.toLong()
                tar.putArchiveEntry(entry)
                if (bytes !== ArchiveBuilder.DIRECTORY) tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        return out.toByteArray()
    }

    /** A PAX record `<length> <key>=<value>\n`, whose length counts itself. */
    private fun paxRecord(key: String, value: String): ByteArray {
        val body = " $key=$value\n"
        var length = body.length + 1
        while ("$length$body".length != length) length = "$length$body".length
        return "$length$body".encodeToByteArray()
    }
}
