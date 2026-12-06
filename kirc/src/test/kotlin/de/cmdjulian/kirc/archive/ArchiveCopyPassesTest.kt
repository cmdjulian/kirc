package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.ints.shouldBeZero
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** A registry-less copy out of a compressed archive should read it in archive order, in one pass, like push does. */
@Timeout(60)
class ArchiveCopyPassesTest {
    @AfterEach
    fun close() {
        withClue("transfer threads left") { Transfers.alive.get().shouldBeZero() }
    }

    @Test
    fun `copying a compressed archive into a layout reads it once more, not once per blob`(@TempDir dir: Path) {
        val layers = (1..6).map { ImageBuilder.layer("layer-$it") }
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = layers)
        val archive = Files.write(
            Files.createTempFile(dir, "archive", ".tar.zst"),
            ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")), Compression.ZSTD),
        )
        ImageArchive.open(archive).use { opened ->
            val source = opened.source()
            val before = opened.passCount
            val result = ImageOperations.copy(source, dir.resolve("layout"), ImageReference.parse("app:v1"))
            result.digest shouldBe image.digest
            // push of the same source continues a single pass (see ArchiveTransferTest); copy should too
            withClue("passes started by copy (before: $before)") { (opened.passCount - before) shouldBeLessThanOrEqual 1 }
        }
    }
}
