package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream

/**
 * V14: a compressed archive stream is decompressed to a spool file, which is then read like an uncompressed archive;
 * the JSON it reads into memory must still be bounded by maxMetadata, as for the same archive opened from a file.
 */
class StreamMaxMetadataTest {
    private val image = ImageBuilder.image(Platform("linux", "amd64"))
    private val tar = ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1")))
    private val small = ArchiveOption.maxMetadata(1024)

    @Test
    fun `a compressed archive stream with more JSON than maxMetadata is rejected`() {
        for (compression in listOf(Compression.GZIP, Compression.ZSTD)) {
            withClue(compression) {
                val bytes = ArchiveBuilder.compress(tar, compression)
                shouldThrow<CorruptArchiveException> {
                    ImageArchive.open(ByteArrayInputStream(bytes), small).use { it.image().metadata() }
                }.message shouldContain "JSON metadata"
            }
        }
    }

    @Test
    fun `a compressed archive stream within maxMetadata opens`() {
        val bytes = ArchiveBuilder.compress(tar, Compression.ZSTD)

        ImageArchive.open(ByteArrayInputStream(bytes)).use { it.image().metadata().manifest.digest shouldBe image.digest }
    }

    @Test
    fun `an uncompressed archive stream reads its JSON from the spool file, like an uncompressed file`() {
        ImageArchive.open(ByteArrayInputStream(tar), small).use { it.image().metadata().manifest.digest shouldBe image.digest }
    }
}
