package de.cmdjulian.kirc.benchmarks

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class LayerTest {
    @Test
    fun `generated data does not depend on read sizes`() {
        val size = 3L * BUFFER_SIZE + 123
        val whole = RandomDataStream(7, size).readAllBytes()
        val small = RandomDataStream(7, size).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(1000)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        whole.shouldHaveSize(size.toInt()) shouldBe small
        RandomDataStream(8, size).readAllBytes() shouldNotBe whole
    }

    @Test
    fun `layer digest matches generated content and round-trips as text`() {
        val layer = Layer.create(seed = 1, size = 100_000)
        val expected = sha256().also { it.update(layer.open().readAllBytes()) }.digestString()
        layer.digest shouldBe expected
        Layer.parse(layer.toString()) shouldBe layer
    }

    @Test
    fun `settings parse key value arguments`() {
        (val layers, val variants, val operations) = Settings.parse(listOf("layers=2", "variants=a,c", "operations=pull"))
        layers shouldBe 2
        variants.shouldContainExactly(Variant.A, Variant.C)
        operations.shouldContainExactly(Operation.PULL)
    }
}
