package de.cmdjulian.kirc.testing

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.image.PullOptions
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.testcontainers.DockerClientFactory
import org.testcontainers.utility.DockerImageName

/** Starts the registry in every mode, with `registry:2` and `registry:3`, and uses it with kirc. Needs Docker. */
class RegistryContainerTest {
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("modes")
    fun `push, resolve and pull with the preconfigured client`(image: DockerImageName, auth: RegistryContainer.Auth, @TempDir target: Path) {
        RegistryContainer(image).withAuth(auth).use { registry ->
            registry.start()
            assertThat(registry.endpoint).endsWith(":${registry.getMappedPort(5000)}")
            val fixture = ImageFixture.multiPlatform(Platform.LINUX_AMD64, Platform.LINUX_ARM64)
            val reference = registry.reference("fixtures/multi:1.0")

            registry.client().use { client ->
                val pushed = fixture.push(client, reference)
                assertThat(pushed.digest).isEqualTo(fixture.digest)
                assertThat(client.images().manifestDigest(reference)).isEqualTo(fixture.digest)
                assertThat(client.tags(registry.repository("fixtures/multi"))).containsExactly("1.0")
                val arm = client.images().resolve(reference, Platform.LINUX_ARM64)
                assertThat(arm.manifestDigest).isEqualTo(fixture.images()[1].digest)
                val pulled = client.images().pull(reference, target, PullOptions.builder().platforms(PlatformFilter.all()).build())
                assertThat(pulled.digest).isEqualTo(fixture.digest)
            }

            if (auth == RegistryContainer.Auth.ANONYMOUS) {
                assertThat(registry.credentials()).isEqualTo(Credentials.Anonymous)
                assertThat(registry.tokenRealm).isNull()
            } else {
                registry.client(registry.username, "wrong").use { client ->
                    assertThatThrownBy { client.images().exists(reference) }.isInstanceOfAny(UnauthorizedException::class.java, DeniedException::class.java)
                }
                registry.anonymousClient().use { client ->
                    assertThatThrownBy { client.images().exists(reference) }.isInstanceOfAny(UnauthorizedException::class.java, DeniedException::class.java)
                }
                assertThat(registry.tokenRealm != null).isEqualTo(auth == RegistryContainer.Auth.TOKEN)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("authenticated")
    fun `configured users replace the default user`(auth: RegistryContainer.Auth) {
        val registry = RegistryContainer().withAuth(auth).withUser("alice", "alice-secret").withUser("bob", "bob-secret")
        registry.use {
            registry.start()
            assertThat(registry.username).isEqualTo("alice")
            assertThat(registry.password).isEqualTo("alice-secret")
            val reference = registry.reference("users/app:1")
            registry.client("bob", "bob-secret").use { ImageFixture.random().push(it, reference) }
            registry.client().use { assertThat(it.images().exists(reference)).isTrue() }
            registry.client(RegistryContainer.DEFAULT_USERNAME, registry.password).use { client ->
                assertThatThrownBy { client.images().exists(reference) }.isInstanceOfAny(UnauthorizedException::class.java, DeniedException::class.java)
            }
        }
    }

    @Test
    fun `the token service is stopped with the registry`() {
        val registry = RegistryContainer().withTokenAuth()
        val realm = registry.use {
            registry.start()
            registry.tokenRealm!!.also { assertThat(reachable(it.host, it.port)).isTrue() }
        }
        assertThat(registry.tokenRealm).isNull()
        assertThat(reachable(realm.host, realm.port)).isFalse()
    }

    @ParameterizedTest(name = "legacy key id {0}")
    @MethodSource("booleans")
    fun `registry 2 accepts tokens only with the legacy key id`(legacy: Boolean) {
        RegistryContainer(RegistryImages.DISTRIBUTION_2).withTokenAuth().withLegacyTokenKeyId(legacy)
            .withTokenServiceImage(RegistryImages.DOCKER_AUTH).use { registry ->
                registry.start()
                registry.client().use { client ->
                    val reference = registry.reference("legacy/app:1")
                    if (legacy) {
                        assertThat(ImageFixture.random().push(client, reference).digest).isNotNull()
                    } else {
                        assertThatThrownBy { ImageFixture.random().push(client, reference) }
                            .isInstanceOfAny(UnauthorizedException::class.java, DeniedException::class.java)
                    }
                }
            }
    }

    @Test
    fun `docker manifest lists push and pull like OCI indexes`(@TempDir target: Path) {
        RegistryContainer().use { registry ->
            registry.start()
            val fixture = ImageFixture.index(
                ImageFixture.builder().docker(true).build(),
                ImageFixture.builder().docker(true).platform(Platform.LINUX_ARM64).build(),
            )
            val reference = registry.reference("docker/list:1")
            registry.client().use { client ->
                assertThat(fixture.push(client, reference).digest).isEqualTo(fixture.digest)
                assertThat(client.images().resolve(reference, Platform.LINUX_ARM64).manifestDigest).isEqualTo(fixture.images()[1].digest)
                val pulled = client.images().pull(reference, target, PullOptions.builder().platforms(PlatformFilter.all()).build())
                assertThat(pulled.digest).isEqualTo(fixture.digest)
            }
        }
    }

    companion object {
        @JvmStatic
        @BeforeAll
        fun docker() {
            val available = DockerClientFactory.instance().isDockerAvailable
            // CI sets KIRC_IT_REQUIRED, as for the integration tests: a broken Docker must fail, not skip
            if (System.getenv("KIRC_IT_REQUIRED") == "true") check(available) { "Docker is not available but KIRC_IT_REQUIRED=true" }
            assumeTrue(available, "Docker is not available")
        }

        @JvmStatic
        fun booleans(): List<Boolean> = listOf(true, false)

        private fun reachable(host: String, port: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress(host, port), 2000) }
            true
        } catch (_: java.io.IOException) {
            false
        }

        @JvmStatic
        fun modes(): List<Arguments> = listOf(RegistryImages.DISTRIBUTION_2, RegistryImages.DISTRIBUTION).flatMap { image ->
            RegistryContainer.Auth.entries.map { Arguments.of(image, it) }
        }

        @JvmStatic
        fun authenticated(): List<RegistryContainer.Auth> = listOf(RegistryContainer.Auth.BASIC, RegistryContainer.Auth.TOKEN)
    }
}
