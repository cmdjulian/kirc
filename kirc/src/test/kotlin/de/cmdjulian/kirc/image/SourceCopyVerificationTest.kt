package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Registry-less copy and export must verify the digests of blobs read from an [ImageSource]. */
class SourceCopyVerificationTest {
    private val reference = ImageReference.parse("example.com/corrupt:v1")

    /** Writes a layout of a one-layer image and flips a byte of that layer (same size, different digest). */
    private fun corruptLayout(dir: Path): Pair<Path, Digest> {
        val layer = ImageBuilder.layer("corrupt")
        val layout = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer)).writeLayout(dir.resolve("src"))
        val digest = layer.descriptor.digest
        val file = layout.resolve("blobs/sha256/${digest.hex}")
        val bytes = Files.readAllBytes(file)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
        Files.write(file, bytes)
        return layout to digest
    }

    @Test
    fun `copy from an OCI layout with a corrupt layer fails and stores no blob under its digest`(@TempDir dir: Path) {
        val (layout, digest) = corruptLayout(dir)
        val target = dir.resolve("dst")

        try {
            shouldThrow<DigestMismatchException> { ImageOperations.copy(ImageSource.ociLayout(layout), target, reference) }
        } finally {
            Files.exists(target.resolve("blobs/sha256/${digest.hex}")).shouldBeFalse()
        }
    }

    @Test
    fun `export from an OCI layout with a corrupt layer fails`(@TempDir dir: Path) {
        val (layout, _) = corruptLayout(dir)

        shouldThrow<DigestMismatchException> {
            ImageOperations.export(ImageSource.ociLayout(layout), reference, ByteArrayOutputStream())
        }
    }
}
