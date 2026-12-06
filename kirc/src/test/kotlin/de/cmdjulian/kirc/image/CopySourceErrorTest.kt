package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** A source registry error while a copy opens a source blob is reported as that error, not as a destination failure. */
@Timeout(60)
class CopySourceErrorTest {
    @Test
    fun `a source blob that is gone fails the copy with not found, without retrying the destination upload`() {
        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("small")))
                source.put("src", image, "v1")
                // the source registry lost the (small, monolithic PUT) layer, e.g. to garbage collection
                val layer = ImageManifest.parse(image.manifestBytes()).layers.single().digest
                source.blobs("src").remove(layer)

                source.client(destination) { maxAttempts(3) }.use { client ->
                    shouldThrow<NotFoundException> { client.images().copy(source.reference("src:v1"), destination.reference("dst:v1")) }
                }

                destination.blob("dst", layer).shouldBeNull()
                withClue("the missing source blob is requested once, not once per retry of the destination PUT") {
                    source.server.requests.filter { it.method == "GET" && it.path.endsWith(layer.toString()) }.shouldHaveSize(1)
                }
            }
        }
    }
}
