package de.cmdjulian.kirc.testing

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** The configuration of [RegistryContainer] users, without starting a container (no Docker needed). */
class RegistryContainerUsersTest {
    @Test
    fun `withUser for an existing user replaces it in place, the first user stays first`() {
        RegistryContainer().withBasicAuth().withUser("alice", "a1").withUser("bob", "b").withUser("alice", "a2").use { registry ->
            registry.username shouldBe "alice"
            registry.password shouldBe "a2"
        }
    }
}
