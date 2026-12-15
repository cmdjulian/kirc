package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeZero
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path

/** A compressed archive is decompressed once into a temporary tar file (like skopeo), then read like a plain one. */
@Timeout(60)
class ArchiveSpoolTest {
    @AfterEach
    fun close() {
        withClue("transfer threads left") { Transfers.alive.get().shouldBeZero() }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `a compressed archive is read from a decompressed temporary copy that close deletes`(compression: Compression, @TempDir dir: Path) {
        val layers = (1..6).map { ImageBuilder.layer("layer-$it") }
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = layers)
        val entries = ArchiveBuilder.oci(Saved(image, "app:v1"))
        val archive = ArchiveBuilder.write(dir, "archive.tar", ArchiveBuilder.tar(entries, compression))

        val spool = ImageArchive.open(archive).use { opened ->
            opened.compression shouldBe compression
            val spool = opened.spoolFile
            if (compression == Compression.NONE) {
                spool.shouldBeNull()
            } else {
                spool.shouldNotBeNull()
                spool shouldNotBe archive
                Files.exists(spool).shouldBeTrue()
                Files.size(spool) shouldBe ArchiveBuilder.tar(entries, Compression.NONE).size.toLong()
            }
            val result = ImageOperations.copy(opened.source(), dir.resolve("layout"), ImageReference.parse("app:v1"))
            result.digest shouldBe image.digest
            spool
        }
        spool?.let { withClue("spool file left after close") { Files.exists(it).shouldBeFalse() } }
    }

    @Test
    fun `a compressed archive that cannot be decompressed is reported with its path`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("one")))
        val gzip = ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")), Compression.GZIP)
        val archive = ArchiveBuilder.write(dir, "cut.tar.gz", gzip.copyOf(gzip.size / 2))

        val failure = shouldThrow<CorruptArchiveException> { ImageArchive.open(archive) }
        failure.message shouldContain archive.toString()
    }
}
