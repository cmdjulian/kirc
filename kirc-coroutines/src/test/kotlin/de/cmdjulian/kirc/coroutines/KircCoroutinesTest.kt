package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.KircVersion
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KircCoroutinesTest {
    @Test
    fun `uses core user agent`() {
        assertThat(KircCoroutines.USER_AGENT).isEqualTo(KircVersion.USER_AGENT)
    }
}
