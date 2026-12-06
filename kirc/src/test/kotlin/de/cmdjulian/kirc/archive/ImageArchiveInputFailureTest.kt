package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.types.shouldNotBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** A failure to read the input stream is no malformed archive and must not surface as [CorruptArchiveException]. */
class ImageArchiveInputFailureTest {
    /** Serves [prefix], then fails like a dropped connection. */
    private class BrokenStream(prefix: ByteArray) : InputStream() {
        private val data = ByteArrayInputStream(prefix)

        override fun read(): Int = data.read().takeIf { it >= 0 } ?: throw IOException("connection reset")

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = data.read(b, off, len)
            if (n <= 0 && len > 0) throw IOException("connection reset")
            return n
        }
    }

    @Test
    fun `a broken input stream is not reported as a corrupt archive`() {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val bytes = ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1")), Compression.NONE)
        val error = runCatching { ImageArchive.open(BrokenStream(bytes.copyOf(1024))) }.exceptionOrNull()
        checkNotNull(error) { "open must fail on a broken stream" }
        error.shouldNotBeInstanceOf<CorruptArchiveException>()
    }
}
