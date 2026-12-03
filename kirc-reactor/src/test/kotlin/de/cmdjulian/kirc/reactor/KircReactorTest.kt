package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.KircVersion
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KircReactorTest {
    @Test
    fun `uses core user agent`() {
        assertThat(KircReactor.USER_AGENT).isEqualTo(KircVersion.USER_AGENT)
    }
}
