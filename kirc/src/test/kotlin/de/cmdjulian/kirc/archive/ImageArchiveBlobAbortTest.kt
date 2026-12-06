package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * F16: when the reader of [ImageArchive.blob] fails or is cancelled, the rest of the blob must be abandoned, not drained
 * and hashed by `close()`. The tail of the blob is corrupted, so a drain shows up as a suppressed
 * DigestMismatchException on the reader's exception.
 */
class ImageArchiveBlobAbortTest {
    @Test
    fun `a reader that is interrupted does not make blob drain and verify the rest`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val entries = ArchiveBuilder.oci(Saved(image, "app:v1"))
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val bytes = entries.getValue(ArchiveBuilder.blob(layer.digest)).copyOf()
        bytes[bytes.size - 9] = (bytes[bytes.size - 9] + 1).toByte()
        entries[ArchiveBuilder.blob(layer.digest)] = bytes
        val file = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(entries))

        ImageArchive.open(file).use { archive ->
            val thrown = shouldThrow<InterruptedException> {
                archive.blob(layer.digest) { input ->
                    input.read()
                    // e.g. a blocking HTTP send of the upload was interrupted by cancellation (flag cleared)
                    throw InterruptedException("cancelled")
                }
            }
            // On current code use {} calls close(), which reads the rest of the blob, hashes it and fails the
            // digest check: proof the remaining content was drained after the reader gave up.
            thrown.suppressed.toList().shouldBeEmpty()
        }
    }
}
