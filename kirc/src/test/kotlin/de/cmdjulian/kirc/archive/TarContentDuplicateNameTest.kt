package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.Compression
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

/** A name written twice (as `tar -r` appends) means its last entry; its earlier JSON content must not be served for it. */
class TarContentDuplicateNameTest {
    @Test
    fun `a later non-JSON entry under the name of an earlier JSON entry is read from the archive`(@TempDir dir: Path) {
        val stale = """{"stale":true}""".toByteArray()
        val layer = ByteArray(4096) { (it % 251).toByte() }
        val file = dir.resolve("img.tar.gz")
        TarArchiveOutputStream(GZIPOutputStream(Files.newOutputStream(file))).use { tar ->
            listOf(stale, layer).forEach { data ->
                tar.putArchiveEntry(TarArchiveEntry("x/layer.tar").apply { size = data.size.toLong() })
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }

        TarContent.open(file, Compression.GZIP, ArchiveSettings.DEFAULT, deleteOnClose = false).use { content ->
            val entry = content.entry("x/layer.tar")!!
            entry.size shouldBe layer.size.toLong()
            content.open(entry).use { it.readAllBytes() } shouldBe layer
            content.open(entry, 100).use { it.readAllBytes() } shouldBe layer.copyOfRange(100, layer.size)
        }
    }
}
