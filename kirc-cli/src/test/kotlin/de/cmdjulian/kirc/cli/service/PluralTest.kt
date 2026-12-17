package de.cmdjulian.kirc.cli.service

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PluralTest {
    @Test
    fun `one takes the singular, every other count the plural`() {
        plural(1, "layer") shouldBe "1 layer"
        plural(0, "layer") shouldBe "0 layers"
        plural(2, "entry", "entries") shouldBe "2 entries"
        plural(1L, "blob") shouldBe "1 blob"
        plural(3L, "blob") shouldBe "3 blobs"
    }
}
