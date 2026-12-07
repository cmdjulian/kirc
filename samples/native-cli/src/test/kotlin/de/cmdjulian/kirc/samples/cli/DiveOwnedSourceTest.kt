package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** `kirc dive docker-daemon:...` must close the daemon source so its spooled `docker save` tar is deleted (U34). */
class DiveOwnedSourceTest {
    private class ClosingSource(private val delegate: ImageSource?) :
        ImageSource,
        AutoCloseable {
        val closes = AtomicInteger()

        override fun root(): Descriptor = delegate?.root() ?: throw IOException("daemon stream broke")

        override fun manifest(descriptor: Descriptor): ByteArray = checkNotNull(delegate).manifest(descriptor)

        override fun blob(descriptor: Descriptor): BlobSource = checkNotNull(delegate).blob(descriptor)

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class EmptyImageSource : ImageSource {
        private val config =
            """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":[]}}""".encodeToByteArray()
        private val configDigest = Digest.of(config)
        private val manifest = (
            """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}",""" +
                """"config":{"mediaType":"${MediaTypes.OCI_CONFIG}","digest":"$configDigest","size":${config.size}},""" +
                """"layers":[]}"""
            ).encodeToByteArray()
        private val manifestDesc = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifest), manifest.size.toLong())

        override fun root(): Descriptor = manifestDesc

        override fun manifest(descriptor: Descriptor): ByteArray = manifest

        override fun blob(descriptor: Descriptor): BlobSource = BlobSource.of(config)
    }

    @Test
    fun `owned source is closed after a successful analysis`() {
        val source = ClosingSource(EmptyImageSource())

        val analysis = runBlocking {
            analyzeOwnedImageSource("docker-daemon:empty:1", source, ImageReference.parse("empty:1"), null, 1)
        }

        analysis.imageName shouldBe "docker-daemon:empty:1"
        source.closes.get() shouldBe 1
    }

    @Test
    fun `owned source is closed when the analysis fails`() {
        val source = ClosingSource(null)

        shouldThrow<IOException> {
            runBlocking { analyzeOwnedImageSource("docker-daemon:broken:1", source, ImageReference.parse("broken:1"), null, 1) }
        }

        source.closes.get() shouldBe 1
    }
}
