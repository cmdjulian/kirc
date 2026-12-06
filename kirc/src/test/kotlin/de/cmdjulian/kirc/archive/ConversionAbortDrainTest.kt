package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.image.SourceReader
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * F13: closing an on-the-fly compressed layer stream before its end (what the transport does when an upload is
 * cancelled, fails or is retried) must not read and hash the rest of the layer from the archive.
 */
@Timeout(60)
class ConversionAbortDrainTest {
    @Test
    fun `closing a converted layer early does not drain the rest of the archive layer`(@TempDir dir: Path) {
        val random = Random(13)
        val content = buildString(LAYER_SIZE) { repeat(LAYER_SIZE) { append('a' + random.nextInt(26)) } }
        val layer = ImageBuilder.layer(mapOf("big.txt" to content), MediaTypes.OCI_LAYER_TAR, Compression.NONE)
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer))
        val file = Files.write(dir.resolve("archive.tar"), ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1"))))

        ImageArchive.open(file).use { archive ->
            val source = archive.source() as ArchiveImageSource
            val resolver = Resolver(SourceReader(source))
            val root = source.root()
            val graph = resolver.graph(root, resolver.manifest(root), PlatformFilter.all())
            val plan = source.plan(graph, resolver, Compression.GZIP)
            val layerDescriptor = graph.blobs.single { it.digest == layer.diffId }
            val conversion = plan.blobs.conversion(layerDescriptor).shouldNotBeNull()

            val pulled = AtomicLong()
            val track: (InputStream) -> InputStream = { raw ->
                object : FilterInputStream(raw) {
                    override fun read(): Int = super.read().also { if (it >= 0) pulled.incrementAndGet() }

                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        super.read(b, off, len).also { if (it > 0) pulled.addAndGet(it.toLong()) }
                }
            }

            val stream = conversion.open(track)
            // the upload starts: one small read of compressed output
            stream.read(ByteArray(16))
            val beforeClose = pulled.get()
            // the transport gives up on the exchange (cancel, error response, retry) and closes the body
            stream.close()

            // only what was already read (one chunk) may have been pulled from the archive, not the whole layer
            (pulled.get() - beforeClose) shouldBeLessThan (layerDescriptor.size / 4)
        }
    }

    private companion object {
        const val LAYER_SIZE = 8 * 1024 * 1024
    }
}
