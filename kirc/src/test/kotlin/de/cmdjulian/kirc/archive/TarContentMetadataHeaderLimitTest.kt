package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayOutputStream
import java.nio.file.Path

/**
 * commons-compress reads a GNU long name or long link (`L`, `K`) and a PAX header (`x`, `g`) whole into memory, as
 * large as the header declares (up to about 2 GiB each). A small compressed archive can declare such a header and
 * run the JVM out of heap while it is indexed; headers above [TarContent.MAX_METADATA_HEADER] must be refused as a
 * corrupt archive before they are buffered.
 */
class TarContentMetadataHeaderLimitTest {
    enum class Header(val flag: Byte) {
        LONG_NAME(TarConstants.LF_GNUTYPE_LONGNAME),
        LONG_LINK(TarConstants.LF_GNUTYPE_LONGLINK),
        PAX(TarConstants.LF_PAX_EXTENDED_HEADER_LC),
        PAX_GLOBAL(TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER),
    }

    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `an oversized GNU long name is refused`(compression: Compression, @TempDir dir: Path) {
        refused(Header.LONG_NAME, compression, dir)
    }

    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `an oversized GNU long link is refused`(compression: Compression, @TempDir dir: Path) {
        refused(Header.LONG_LINK, compression, dir)
    }

    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `an oversized PAX header is refused`(compression: Compression, @TempDir dir: Path) {
        refused(Header.PAX, compression, dir)
    }

    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `an oversized global PAX header is refused`(compression: Compression, @TempDir dir: Path) {
        refused(Header.PAX_GLOBAL, compression, dir)
    }

    @Test
    fun `an oversized header is refused when the archive is read from a stream`() {
        val tar = ArchiveBuilder.compress(oversized(Header.PAX), Compression.GZIP)

        shouldThrow<CorruptArchiveException> {
            ImageArchive.open(tar.inputStream()).close()
        }.message shouldContain "metadata header"
    }

    @Test
    fun `many GNU long names that are each below the limit are refused together`(@TempDir dir: Path) {
        refusedInTotal(Header.LONG_NAME, dir)
    }

    @Test
    fun `many global PAX headers that are each below the limit are refused together`(@TempDir dir: Path) {
        refusedInTotal(Header.PAX_GLOBAL, dir)
    }

    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `long names below the limit are still read`(compression: Compression, @TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("base")))
        val entries = ArchiveBuilder.oci(Saved(image, "app:v1"))
        // a long PAX path and a long GNU name, both well below the limit, before the image
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            putFile(tar, "p/" + "a".repeat(64 * 1024), "xyz".encodeToByteArray())
        }
        val gnu = ByteArrayOutputStream()
        TarArchiveOutputStream(gnu).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
            putFile(tar, "g/" + "b".repeat(64 * 1024), "xyz".encodeToByteArray())
        }
        val tar = out.toByteArray().withoutEnd() + gnu.toByteArray().withoutEnd() + ArchiveBuilder.tar(entries)
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.compress(tar, compression))

        ImageArchive.open(path).use { archive ->
            archive.metadata().manifest.digest shouldBe image.digest
            archive.verify()
        }
    }

    private fun refused(header: Header, compression: Compression, dir: Path) {
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.compress(oversized(header), compression))

        shouldThrow<CorruptArchiveException> {
            ImageArchive.open(path).close()
        }.message shouldContain "metadata header"
    }

    /**
     * Each header is allowed on its own, but the names they declare are kept for every entry (and global PAX headers
     * are merged and kept for the rest of the stream): their sum must stay below [TarContent.MAX_METADATA_HEADERS].
     */
    private fun refusedInTotal(header: Header, dir: Path) {
        val count = (TarContent.MAX_METADATA_HEADERS / TarContent.MAX_METADATA_HEADER).toInt() + 1
        val tar = ByteArrayOutputStream()
        repeat(count) { i ->
            tar.write(metadataEntry(header, TarContent.MAX_METADATA_HEADER.toInt() - 64, i.toString().padStart(5, '0')).withoutEnd())
        }
        tar.write(ByteArray(1024))
        val path = ArchiveBuilder.write(dir, "image.tar.gz", ArchiveBuilder.compress(tar.toByteArray(), Compression.GZIP))

        shouldThrow<CorruptArchiveException> {
            ImageArchive.open(path).close()
        }.message shouldContain "metadata headers"
    }

    /** A [header] of about [size] bytes whose name or key starts with [prefix], followed by a file named after it. */
    private fun metadataEntry(header: Header, size: Int, prefix: String): ByteArray {
        val data = when (header) {
            Header.LONG_NAME, Header.LONG_LINK -> (prefix + "a".repeat(size - prefix.length)).encodeToByteArray()
            Header.PAX -> paxRecord("path", size)
            Header.PAX_GLOBAL -> paxRecord("k$prefix", size)
        }
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            val flag = if (header == Header.PAX_GLOBAL) TarConstants.LF_PAX_EXTENDED_HEADER_LC else header.flag
            val meta = TarArchiveEntry("././@LongLink", flag)
            meta.size = data.size.toLong()
            tar.putArchiveEntry(meta)
            tar.write(data)
            tar.closeArchiveEntry()
            putFile(tar, "f$prefix", "hello".encodeToByteArray())
        }
        return out.toByteArray().also { if (header == Header.PAX_GLOBAL) retype(it, header.flag) }
    }

    /** A tar whose first entry is a [header] just above the limit, followed by a small file `a`. */
    private fun oversized(header: Header): ByteArray {
        val size = TarContent.MAX_METADATA_HEADER.toInt() + 1
        val data = when (header) {
            Header.LONG_NAME, Header.LONG_LINK -> ByteArray(size) { 'a'.code.toByte() }
            Header.PAX -> paxRecord("path", size)
            Header.PAX_GLOBAL -> paxRecord("comment", size)
        }
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            // the writer refuses data for a global PAX header: write a PAX header and retype it below
            val flag = if (header == Header.PAX_GLOBAL) TarConstants.LF_PAX_EXTENDED_HEADER_LC else header.flag
            val meta = TarArchiveEntry("././@LongLink", flag)
            meta.size = data.size.toLong()
            tar.putArchiveEntry(meta)
            tar.write(data)
            tar.closeArchiveEntry()
            putFile(tar, "a", "hello".encodeToByteArray())
        }
        return out.toByteArray().also { if (header == Header.PAX_GLOBAL) retype(it, header.flag) }
    }

    /** Sets the type of the first header of [tar] to [flag] and updates its checksum. */
    private fun retype(tar: ByteArray, flag: Byte) {
        tar[TYPE_OFFSET] = flag
        for (i in CHECKSUM_OFFSET until CHECKSUM_OFFSET + CHECKSUM_LENGTH) tar[i] = ' '.code.toByte()
        val sum = (0 until 512).sumOf { tar[it].toInt() and 0xff }
        "%06o".format(sum).encodeToByteArray().copyInto(tar, CHECKSUM_OFFSET)
        tar[CHECKSUM_OFFSET + 6] = 0
    }

    private fun putFile(tar: TarArchiveOutputStream, name: String, bytes: ByteArray) {
        val entry = TarArchiveEntry(name)
        entry.size = bytes.size.toLong()
        tar.putArchiveEntry(entry)
        tar.write(bytes)
        tar.closeArchiveEntry()
    }

    /** The tar without its end-of-archive records and block padding, so another tar can follow it. */
    private fun ByteArray.withoutEnd(): ByteArray {
        var end = size
        while (end >= 512 && copyOfRange(end - 512, end).all { it == 0.toByte() }) end -= 512
        return copyOfRange(0, end)
    }

    /** A PAX record `<length> <key>=<value>\n` of at least [size] bytes, whose length counts itself. */
    private fun paxRecord(key: String, size: Int): ByteArray {
        val body = " $key=${"a".repeat(size)}\n"
        var length = body.length + 1
        while ("$length$body".length != length) length = "$length$body".length
        return "$length$body".encodeToByteArray()
    }

    private companion object {
        const val CHECKSUM_OFFSET = 148
        const val CHECKSUM_LENGTH = 8
        const val TYPE_OFFSET = 156
    }
}
