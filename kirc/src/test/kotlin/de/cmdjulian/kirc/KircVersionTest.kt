package de.cmdjulian.kirc

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KircVersionTest {
    @Test
    fun `user agent contains version`() {
        assertThat(KircVersion.VERSION).isNotBlank()
        assertThat(KircVersion.USER_AGENT).isEqualTo("kirc/${KircVersion.VERSION}")
    }
}
