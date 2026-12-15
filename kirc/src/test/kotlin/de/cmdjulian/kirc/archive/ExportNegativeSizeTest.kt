package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.withNegativeLayerSizes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream

/**
 * V67: a registry export of a manifest whose layer descriptor carries a negative size fails with an
 * [InvalidManifestException], not with the tar writer's IllegalArgumentException or the prefetcher's IOException.
 */
@Timeout(60)
class ExportNegativeSizeTest {
    private val amd64 = Platform.parse("linux/amd64")

    @ParameterizedTest
    @ValueSource(ints = [1, 3])
    fun `a layer with a negative descriptor size fails the export with InvalidManifestException`(parallelism: Int) {
        FakeRegistry().use { registry ->
            val layers = (1..3).map { ImageBuilder.layer("layer-$it") }
            registry.put("app", withNegativeLayerSizes(ImageBuilder.image(amd64, layers = layers)), "v1")

            registry.client().use { client ->
                val error = shouldThrow<InvalidManifestException> {
                    client.images().export(registry.reference("app:v1"), ByteArrayOutputStream(), ExportOption.parallelism(parallelism))
                }
                error.message shouldContain "negative size"
            }
        }
    }
}
