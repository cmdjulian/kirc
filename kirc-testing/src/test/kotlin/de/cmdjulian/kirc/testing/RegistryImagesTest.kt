package de.cmdjulian.kirc.testing

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RegistryImagesTest {
    @Test
    fun `distribution image is registry`() {
        assertThat(RegistryImages.DISTRIBUTION.repository).isEqualTo("registry")
    }
}
