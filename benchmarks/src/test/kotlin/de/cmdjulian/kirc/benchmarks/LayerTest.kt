package de.cmdjulian.kirc.benchmarks

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class LayerTest {
    @Test
    fun `generated data does not depend on read sizes`() {
        val size = 3L * BUFFER_SIZE + 123
        val whole = RandomDataStream(7, size).readAllBytes()
        val small = RandomDataStream(7, size).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(1000)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        assertThat(whole).hasSize(size.toInt()).isEqualTo(small)
        assertThat(RandomDataStream(8, size).readAllBytes()).isNotEqualTo(whole)
    }

    @Test
    fun `layer digest matches generated content and round-trips as text`() {
        val layer = Layer.create(seed = 1, size = 100_000)
        val expected = sha256().also { it.update(layer.open().readAllBytes()) }.digestString()
        assertThat(layer.digest).isEqualTo(expected)
        assertThat(Layer.parse(layer.toString())).isEqualTo(layer)
    }

    @Test
    fun `settings parse key value arguments`() {
        val settings = Settings.parse(listOf("layers=2", "variants=a,c", "operations=pull"))
        assertThat(settings.layers).isEqualTo(2)
        assertThat(settings.variants).containsExactly(Variant.A, Variant.C)
        assertThat(settings.operations).containsExactly(Operation.PULL)
    }
}
