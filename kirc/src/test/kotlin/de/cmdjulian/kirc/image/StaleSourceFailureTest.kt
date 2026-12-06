package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * F53: a source read error of an attempt the transport already retried must not be reported instead of the failure of
 * the later attempt that read the source completely.
 */
@Timeout(60)
class StaleSourceFailureTest {
    @Test
    fun `a push reports the destination failure of the retried attempt, not the stale source error of the first`(@TempDir dir: Path) {
        FakeRegistry().use { destination ->
            val bytes = Random.nextBytes(64 * 1024)
            val layer = Digest.of(bytes)
            val image =
                ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(TestLayer(bytes, layer, MediaTypes.OCI_LAYER_TAR)))
            val layout = image.writeLayout(dir)
            val delegate = ImageSource.ociLayout(layout)
            val reads = AtomicInteger()
            // the first read of the layer fails with a retryable IOException, later ones succeed
            val flakySource = object : ImageSource by delegate {
                override fun blob(descriptor: Descriptor): BlobSource {
                    if (descriptor.digest != layer) return delegate.blob(descriptor)
                    return BlobSource.of({
                        if (reads.incrementAndGet() == 1) {
                            object : InputStream() {
                                override fun read(): Int = throw IOException("transient source read failure")
                            }
                        } else {
                            ByteArrayInputStream(bytes)
                        }
                    }, bytes.size.toLong(), layer)
                }
            }
            // the destination answers every completing PUT of the layer with 503
            val puts = AtomicInteger()
            destination.upload = { _, exchange ->
                if (exchange.requestMethod == "PUT" && exchange.requestURI.rawQuery.orEmpty().contains(layer.hex)) {
                    puts.incrementAndGet()
                    try {
                        exchange.requestBody.readAllBytes()
                    } catch (_: IOException) {
                        // the first attempt aborts its body
                    }
                    exchange.respond(503, "unavailable")
                    true
                } else {
                    false
                }
            }

            val failure = destination.client { maxAttempts(2) }.use {
                shouldThrowAny { it.images().push(destination.reference("dst:v1"), flakySource) }
            }

            withClue("the source was read again by the retried PUT") { reads.get() shouldBeGreaterThanOrEqual 2 }
            withClue("the retried PUT reached the destination") { puts.get() shouldBeGreaterThanOrEqual 1 }
            withClue("reported: $failure") {
                failure.shouldBeInstanceOf<UnexpectedStatusException>()
            }
        }
    }
}
