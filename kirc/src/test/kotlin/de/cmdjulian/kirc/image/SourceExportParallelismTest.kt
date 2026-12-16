package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** A registry-less export honours an explicit [TransferOption.parallelism] (blobs prefetched) with the same result. */
class SourceExportParallelismTest {
    private val reference = ImageReference.parse("example.com/parallel:v1")

    private val layers = (1..4).map { ImageBuilder.layer("layer-$it") }

    private fun layout(dir: Path): Path = ImageBuilder.image(Platform("linux", "amd64"), layers = layers).writeLayout(dir.resolve("src"))

    /** The bytes of the [blobs] the archive [path] holds, by digest. */
    private fun contents(path: Path, blobs: List<Descriptor>): Map<String, List<Byte>> = ImageArchive.open(path).use { archive ->
        blobs.associate { blob -> blob.digest.toString() to archive.blob(blob.digest) { it.readAllBytes() }.toList() }
    }

    @Test
    fun `export with parallelism writes the same layers as a sequential export`(@TempDir dir: Path) {
        val layout = layout(dir)
        val sequential = dir.resolve("sequential.tar")
        val parallel = dir.resolve("parallel.tar")

        ImageOperations.export(ImageSource.ociLayout(layout), reference, sequential, ArchiveFormat.OCI)
        val result =
            ImageOperations.export(ImageSource.ociLayout(layout), reference, parallel, ArchiveFormat.OCI, TransferOption.parallelism(3))

        result.blobs shouldHaveSize 5
        contents(parallel, result.blobs) shouldBe contents(sequential, result.blobs)
    }

    @Test
    fun `export with parallelism still verifies every blob`(@TempDir dir: Path) {
        val layout = layout(dir)
        val victim = layout.resolve("blobs/sha256/${layers[2].descriptor.digest.hex}")
        val bytes = Files.readAllBytes(victim)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
        Files.write(victim, bytes)

        shouldThrow<DigestMismatchException> {
            ImageOperations.export(ImageSource.ociLayout(layout), reference, ByteArrayOutputStream(), TransferOption.parallelism(3))
        }
    }
}
