package de.cmdjulian.kirc

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import org.junit.jupiter.api.Test

class KircVersionTest {
    @Test
    fun `user agent contains version`() {
        KircVersion.VERSION.shouldNotBeBlank()
        KircVersion.USER_AGENT shouldBe "kirc/${KircVersion.VERSION}"
    }
}
