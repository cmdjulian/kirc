package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.image.Compression
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path

/**
 * The [ArchiveOption.maxEntries] limit must stop indexing as soon as it is exceeded, so headers after the limit are
 * never parsed (and never held in memory). The uncompressed path builds a `TarFile`, which parses every header
 * eagerly before the limit is checked: a header after the limit is still read, which here surfaces as a parse error
 * instead of the "more than N entries" refusal (and on a huge archive as an OutOfMemoryError).
 */
class TarContentMaxEntriesTest {
    @ParameterizedTest
    @EnumSource(Compression::class)
    fun `headers after the maxEntries limit are never parsed`(compression: Compression, @TempDir dir: Path) {
        // three empty files (one header block each), then a garbage header past the limit of 2
        val files = ArchiveBuilder.tar(linkedMapOf("a" to ByteArray(0), "b" to ByteArray(0), "c" to ByteArray(0)))
        val garbage = ByteArray(512) { 'A'.code.toByte() }
        val tar = files.copyOfRange(0, 3 * 512) + garbage + ByteArray(1024)
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.compress(tar, compression))

        shouldThrow<CorruptArchiveException> {
            ImageArchive.open(path, ArchiveOption.maxEntries(2)).close()
        }.message shouldContain "more than 2 entries"
    }
}
