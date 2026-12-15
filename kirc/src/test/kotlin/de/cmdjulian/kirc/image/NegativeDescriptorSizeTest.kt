package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * V10: a manifest whose layer descriptor carries a negative size is rejected once, with an [InvalidManifestException],
 * on every transfer path instead of failing a transfer thread with a raw IllegalArgumentException.
 */
@Timeout(60)
class NegativeDescriptorSizeTest {
    private val image = withNegativeLayerSizes(ImageBuilder.image(Platform("linux", "amd64")))

    @Test
    fun `a registry copy of a manifest with a negative layer size fails with InvalidManifestException`() {
        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                source.put("src", image, "v1")

                source.client(destination).use { client ->
                    val error = shouldThrow<InvalidManifestException> {
                        client.images().copy(source.reference("src:v1"), destination.reference("dst:v1"))
                    }
                    error.message shouldContain "negative size"
                }
                destination.blobs("dst").keys.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `a push of a source with a negative layer size fails with InvalidManifestException`() {
        FakeRegistry().use { registry ->
            registry.client().use { client ->
                shouldThrow<InvalidManifestException> { client.images().push(registry.reference("dst:v1"), image.source()) }
            }
            registry.blobs("dst").keys.shouldBeEmpty()
        }
    }

    @Test
    fun `a local copy of a source with a negative layer size fails with InvalidManifestException`(@TempDir dir: Path) {
        shouldThrow<InvalidManifestException> {
            ImageOperations.copy(image.source(), dir.resolve("layout"), ImageReference.parse("app:v1"))
        }
    }
}
