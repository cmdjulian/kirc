package de.cmdjulian.kirc.testing

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.or
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.beInstanceOf
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.ContainerLaunchException
import org.testcontainers.utility.DockerImageName
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Path

/** Starts the registry in every mode, with `registry:2` and `registry:3`, and uses it with kirc. Needs Docker. */
class RegistryContainerTest {
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("modes")
    fun `push, resolve and pull with the preconfigured client`(
        image: DockerImageName,
        auth: RegistryContainer.Auth,
        @TempDir target: Path,
    ) {
        RegistryContainer(image).withAuth(auth).use { registry ->
            registry.start()
            registry.endpoint shouldEndWith ":${registry.getMappedPort(5000)}"
            val fixture = ImageFixture.multiPlatform(Platform.LINUX_AMD64, Platform.LINUX_ARM64)
            val reference = registry.reference("fixtures/multi:1.0")

            registry.client().use { client ->
                val pushed = fixture.push(client, reference)
                pushed.digest shouldBe fixture.digest
                client.images().manifestDigest(reference) shouldBe fixture.digest
                client.tags(registry.repository("fixtures/multi")).shouldContainExactly("1.0")
                val arm = client.images().resolve(reference, Platform.LINUX_ARM64)
                arm.manifestDigest shouldBe fixture.images()[1].digest
                val pulled = client.images().pull(reference, target, PlatformFilter.all())
                pulled.digest shouldBe fixture.digest
            }

            if (auth == RegistryContainer.Auth.ANONYMOUS) {
                registry.credentials() shouldBe Credentials.Anonymous
                registry.tokenRealm.shouldBeNull()
            } else {
                registry.client(registry.username, "wrong").use { client ->
                    shouldThrowAny { client.images().exists(reference) } should
                        (beInstanceOf<UnauthorizedException>() or beInstanceOf<DeniedException>())
                }
                registry.anonymousClient().use { client ->
                    shouldThrowAny { client.images().exists(reference) } should
                        (beInstanceOf<UnauthorizedException>() or beInstanceOf<DeniedException>())
                }
                (registry.tokenRealm != null) shouldBe (auth == RegistryContainer.Auth.TOKEN)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("authenticated")
    fun `configured users replace the default user`(auth: RegistryContainer.Auth) {
        val registry = RegistryContainer().withAuth(auth).withUser("alice", "alice-secret").withUser("bob", "bob-secret")
        registry.use {
            registry.start()
            registry.username shouldBe "alice"
            registry.password shouldBe "alice-secret"
            val reference = registry.reference("users/app:1")
            registry.client("bob", "bob-secret").use { client -> ImageFixture.random().push(client, reference) }
            registry.client().use { client -> client.images().exists(reference).shouldBeTrue() }
            registry.client(RegistryContainer.DEFAULT_USERNAME, registry.password).use { client ->
                shouldThrowAny { client.images().exists(reference) } should
                    (beInstanceOf<UnauthorizedException>() or beInstanceOf<DeniedException>())
            }
        }
    }

    @Test
    fun `the token service is stopped with the registry`() {
        val registry = RegistryContainer().withTokenAuth()
        val realm = registry.use {
            registry.start()
            registry.tokenRealm!!.also { realm -> reachable(realm.host, realm.port).shouldBeTrue() }
        }
        registry.tokenRealm.shouldBeNull()
        reachable(realm.host, realm.port).shouldBeFalse()
    }

    @Test
    fun `the token service is stopped when the registry fails to start`() {
        // the registry image is never pulled and does not exist, so creating the registry container fails after
        // configure() started the token service (and before Testcontainers has a container id it would stop)
        val registry = RegistryContainer("kirc-testing/does-not-exist:0").withTokenAuth().withImagePullPolicy { false }
        registry.use {
            shouldThrow<ContainerLaunchException> { registry.start() }
            registry.tokenRealm.shouldBeNull()
            DockerClientFactory.instance().client().listContainersCmd()
                .withLabelFilter(mapOf(DockerClientFactory.TESTCONTAINERS_SESSION_ID_LABEL to DockerClientFactory.SESSION_ID))
                .exec().filter { container -> "docker_auth" in container.image }.shouldBeEmpty()
        }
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
                        ImageFixture.random().push(client, reference).digest.shouldNotBeNull()
                    } else {
                        shouldThrowAny { ImageFixture.random().push(client, reference) } should
                            (beInstanceOf<UnauthorizedException>() or beInstanceOf<DeniedException>())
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
                fixture.push(client, reference).digest shouldBe fixture.digest
                client.images().resolve(reference, Platform.LINUX_ARM64).manifestDigest shouldBe fixture.images()[1].digest
                val pulled = client.images().pull(reference, target, PlatformFilter.all())
                pulled.digest shouldBe fixture.digest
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
        } catch (_: IOException) {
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
