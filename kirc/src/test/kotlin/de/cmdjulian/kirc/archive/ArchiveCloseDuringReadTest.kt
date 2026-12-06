package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import kotlin.random.Random

/** F63: closing a compressed archive while a blob read is running must not report the archive as corrupt. */
class ArchiveCloseDuringReadTest {
    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class, names = ["GZIP", "ZSTD"])
    fun `closing the archive during a blob read aborts the read with IllegalStateException, not a corruption report`(
        compression: Compression,
        @TempDir dir: Path,
    ) {
        val random = Random(63)
        val content = buildString { repeat(1 shl 20) { append('a' + random.nextInt(26)) } }
        val layer = ImageBuilder.layer(mapOf("big.txt" to content), MediaTypes.OCI_LAYER_TAR, Compression.NONE)
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer))
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")), compression))
        val archive = ImageArchive.open(path)
        // what verify()/push see: the archive is closed (e.g. SuspendingImageArchive.close()) while the read is in flight
        shouldThrow<IllegalStateException> {
            archive.blob(layer.descriptor.digest) { stream ->
                stream.readNBytes(64 * 1024)
                archive.close()
                stream.readAllBytes()
            }
        }
    }
}
