package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Registry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

@Timeout(60)
@DisabledOnOs(OS.WINDOWS)
class DockerConfigCredentialProviderTest {
    @TempDir
    lateinit var dir: Path

    private val home by lazy { dir.resolve("home") }
    private val fake by lazy { FakeCredentialHelper(dir.resolve("bin")) }

    private fun basic(user: String) = Credentials.Basic(user, "$user-pass")

    private fun provider(environment: Map<String, String> = emptyMap(), configure: DockerConfigCredentialProvider.Builder.() -> Unit = {}) =
        DockerConfigCredentialProvider.builder()
            .environment(mapOf("PATH" to fake.dir.toString()) + environment)
            .homeDirectory(home)
            .apply(configure)
            .build()

    private fun writeHome(config: DockerConfig) = config.write(home.resolve(".docker/config.json"))

    @Test
    fun `reads the config of the home directory`() {
        writeHome(DockerConfig.of(mapOf("docker.io" to basic("hub"), "ghcr.io" to basic("gh"))))

        val provider = provider()

        assertThat(provider.credentials(Registry.DOCKER_HUB)).isEqualTo(basic("hub"))
        assertThat(provider.credentials(Registry("ghcr.io"))).isEqualTo(basic("gh"))
        assertThat(provider.credentials(Registry("quay.io"))).isEqualTo(Credentials.Anonymous)
    }

    @Test
    fun `without any config everything is anonymous`() {
        assertThat(provider().credentials(Registry.DOCKER_HUB)).isEqualTo(Credentials.Anonymous)
        assertThat(provider().configs()).isEmpty()
    }

    @Test
    fun `credHelpers win over credsStore, which wins over auths`() {
        writeHome(
            DockerConfig.builder()
                .auth("found.example", basic("file"))
                .auth("token.example", basic("file"))
                .auth("unknown.example", basic("file"))
                .auth("plain.example", basic("file"))
                .credsStore("missing-store")
                .credHelper("found.example", fake.name)
                .credHelper("token.example", fake.name)
                .credHelper("unknown.example", fake.name)
                .credHelper("plain.example", "")
                .build(),
        )

        val provider = provider { failOnHelperError(true) }

        assertThat(provider.credentials(Registry("found.example"))).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        assertThat(provider.credentials(Registry("token.example"))).isEqualTo(Credentials.IdentityToken("identity-secret"))
        // the helper is responsible: no credentials there means anonymous, like Docker
        assertThat(provider.credentials(Registry("unknown.example"))).isEqualTo(Credentials.Anonymous)
        // an empty credHelpers entry selects auths although credsStore is set
        assertThat(provider.credentials(Registry("plain.example"))).isEqualTo(basic("file"))
        assertThatThrownBy { provider.credentials(Registry("other.example")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("credential helper docker-credential-missing-store not found in the search path")
        assertThat(fake.calls).containsExactly("get found.example", "get token.example", "get unknown.example")
    }

    @Test
    fun `credsStore is asked with Docker Hub's key`() {
        writeHome(DockerConfig.builder().credsStore(fake.name).build())

        assertThat(provider().credentials(Registry("index.docker.io"))).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        assertThat(fake.calls).containsExactly("get https://index.docker.io/v1/")
    }

    @Test
    fun `failing helpers are ignored like Docker does, falling back to auths`() {
        writeHome(
            DockerConfig.builder()
                .auth("error.example", basic("file"))
                .credHelper("error.example", fake.name)
                .credHelper("slow.example", fake.name)
                .credHelper("missing.example", "not-installed")
                .auth("missing.example", basic("file2"))
                .credHelper("evil.example", "../../bin/sh")
                .build(),
        )

        val provider = provider { helperTimeout(Duration.ofMillis(300)) }

        assertThat(provider.credentials(Registry("error.example"))).isEqualTo(basic("file"))
        assertThat(provider.credentials(Registry("slow.example"))).isEqualTo(Credentials.Anonymous)
        assertThat(provider.credentials(Registry("missing.example"))).isEqualTo(basic("file2"))
        assertThat(provider.credentials(Registry("evil.example"))).isEqualTo(Credentials.Anonymous)

        val strict = provider { failOnHelperError(true) }
        assertThatThrownBy { strict.credentials(Registry("error.example")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessageContaining("keychain locked")
        assertThatThrownBy { strict.credentials(Registry("evil.example")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("invalid credential helper name in Docker config: \"../../bin/sh\"")
    }

    @Test
    fun `DOCKER_AUTH_CONFIG comes first, the config file is the fallback`() {
        writeHome(DockerConfig.of(mapOf("a.io" to basic("file-a"), "b.io" to basic("file-b"))))
        val env = DockerConfig.of("a.io", basic("env-a")).toJson()

        val provider = provider(mapOf("DOCKER_AUTH_CONFIG" to env))

        assertThat(provider.credentials(Registry("a.io"))).isEqualTo(basic("env-a"))
        assertThat(provider.credentials(Registry("b.io"))).isEqualTo(basic("file-b"))
        assertThat(provider.configs()).hasSize(2)
    }

    @Test
    fun `a credential helper of DOCKER_AUTH_CONFIG without credentials falls back to the config file`() {
        writeHome(DockerConfig.of(mapOf("found.example" to basic("file-found"), "unknown.example" to basic("file-unknown"))))
        val env = DockerConfig.builder().credHelper("found.example", fake.name).credHelper("unknown.example", fake.name).build().toJson()

        val provider = provider(mapOf("DOCKER_AUTH_CONFIG" to env)) { failOnHelperError(true) }

        assertThat(provider.credentials(Registry("found.example"))).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        assertThat(provider.credentials(Registry("unknown.example"))).isEqualTo(basic("file-unknown"))
        assertThat(fake.calls).containsExactly("get found.example", "get unknown.example")
    }

    @Test
    fun `the helper search path comes from the environment, ignoring case like Windows`() {
        writeHome(DockerConfig.builder().credHelper("found.example", fake.name).build())
        val found = Credentials.Basic("helper-user", "helper:secret")

        val windowsCase = DockerConfigCredentialProvider.builder().environment(mapOf("Path" to fake.dir.toString())).homeDirectory(home).build()
        assertThat(windowsCase.credentials(Registry("found.example"))).isEqualTo(found)
        // an explicit search path wins over the environment
        val explicit = provider { helperSearchPath(dir.resolve("nowhere").toString()) }
        assertThat(explicit.credentials(Registry("found.example"))).isEqualTo(Credentials.Anonymous)
    }

    @Test
    fun `on Windows PATHEXT of the environment selects the helper's extension`() {
        val winDir = Files.createDirectories(dir.resolve("winbin"))
        Files.copy(fake.dir.resolve("docker-credential-${fake.name}"), winDir.resolve("docker-credential-${fake.name}.bat"))
        writeHome(DockerConfig.builder().credHelper("found.example", fake.name).auth("found.example", basic("file")).build())
        fun windowsProvider(pathExt: String) = DockerConfigCredentialProvider.builder()
            .environment(mapOf("Path" to "C:\\nowhere;$winDir", "PathExt" to pathExt))
            .homeDirectory(home)
            .helperWindows(true)
            .build()

        assertThat(windowsProvider(".EXE;.BAT").credentials(Registry("found.example"))).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        // not installed with these extensions: the auths entry is used
        assertThat(windowsProvider(".EXE").credentials(Registry("found.example"))).isEqualTo(basic("file"))
    }

    @Test
    fun `DOCKER_CONFIG replaces the home directory`() {
        writeHome(DockerConfig.of("a.io", basic("home")))
        DockerConfig.of("a.io", basic("custom")).write(dir.resolve("custom/config.json"))

        assertThat(provider(mapOf("DOCKER_CONFIG" to dir.resolve("custom").toString())).credentials(Registry("a.io"))).isEqualTo(basic("custom"))
        assertThat(provider(mapOf("DOCKER_CONFIG" to dir.resolve("empty").toString())).credentials(Registry("a.io")))
            .isEqualTo(Credentials.Anonymous)
    }

    @Test
    fun `podman auth files are searched only when enabled, after Docker's`() {
        writeHome(DockerConfig.of("a.io", basic("docker")))
        Files.createDirectories(home.resolve(".config/containers"))
        Files.writeString(
            home.resolve(".config/containers/auth.json"),
            """{"auths":{"a.io":{"auth":"cG9kbWFuOng="},"docker.io":{"auth":"aHViOng="},"quay.io/org":{"auth":"cXVheTp4"}}}""",
        )
        val runtime = dir.resolve("run")
        DockerConfig.of("quay.io", basic("runtime")).write(runtime.resolve("containers/auth.json"))

        val off = provider()
        val on = provider(mapOf("XDG_RUNTIME_DIR" to runtime.toString())) { containersAuth(true) }

        assertThat(off.credentials(Registry.DOCKER_HUB)).isEqualTo(Credentials.Anonymous)
        assertThat(on.credentials(Registry("a.io"))).isEqualTo(basic("docker"))
        assertThat(on.credentials(Registry.DOCKER_HUB)).isEqualTo(Credentials.Basic("hub", "x"))
        assertThat(on.credentials(Registry("quay.io"))).isEqualTo(basic("runtime"))

        val authFile = provider(mapOf("REGISTRY_AUTH_FILE" to home.resolve(".config/containers/auth.json").toString(), "XDG_RUNTIME_DIR" to runtime.toString())) {
            containersAuth(true)
        }
        assertThat(authFile.credentials(Registry("quay.io"))).isEqualTo(Credentials.Basic("quay", "x"))
    }

    @Test
    fun `an explicit file or config replaces the default locations`() {
        writeHome(DockerConfig.of("a.io", basic("home")))
        val file = dir.resolve("kaniko/config.json")
        DockerConfig.of("a.io", basic("kaniko")).write(file)

        assertThat(provider { configFile(file) }.credentials(Registry("a.io"))).isEqualTo(basic("kaniko"))
        assertThat(provider { configFile(dir.resolve("missing.json")) }.credentials(Registry("a.io"))).isEqualTo(Credentials.Anonymous)
        assertThat(provider { config(DockerConfig.of("a.io", basic("static"))) }.credentials(Registry("a.io"))).isEqualTo(basic("static"))
        assertThat(provider { config(DockerConfig.builder().credHelper("a.io", fake.name).build()) }.credentials(Registry("found.example")))
            .isEqualTo(Credentials.Anonymous)
    }

    @Test
    fun `reads again on every lookup without a TTL`() {
        val provider = provider()
        assertThat(provider.credentials(Registry("a.io"))).isEqualTo(Credentials.Anonymous)

        writeHome(DockerConfig.of("a.io", basic("later")))

        assertThat(provider.credentials(Registry("a.io"))).isEqualTo(basic("later"))
    }

    @Test
    fun `caches configs and helper results for the TTL`() {
        writeHome(DockerConfig.builder().auth("a.io", basic("first")).credHelper("found.example", fake.name).build())
        val clock = MutableClock()
        val provider = provider { cacheTtl(Duration.ofMinutes(5)).clock(clock) }

        assertThat(provider.credentials(Registry("a.io"))).isEqualTo(basic("first"))
        assertThat(provider.credentials(Registry("found.example"))).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        writeHome(DockerConfig.builder().auth("a.io", basic("second")).credHelper("found.example", fake.name).build())
        assertThat(provider.credentials(Registry("a.io"))).isEqualTo(basic("first"))
        assertThat(provider.credentials(Registry("found.example"))).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        assertThat(fake.calls).hasSize(1)

        clock.now = clock.now.plus(Duration.ofMinutes(5))
        assertThat(provider.credentials(Registry("a.io"))).isEqualTo(basic("second"))
        assertThat(provider.credentials(Registry("found.example"))).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        assertThat(fake.calls).hasSize(2)

        writeHome(DockerConfig.of("a.io", basic("third")))
        provider.reload()
        assertThat(provider.credentials(Registry("a.io"))).isEqualTo(basic("third"))
    }

    @Test
    fun `malformed configs fail the lookup`() {
        Files.createDirectories(home.resolve(".docker"))
        Files.writeString(home.resolve(".docker/config.json"), """{"auths":{"a.io":{"auth":"%%%"}}}""")

        assertThatThrownBy { provider().credentials(Registry("a.io")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessageContaining("auth is not valid base64")
    }

    @Test
    fun `factories and chaining`() {
        val file = dir.resolve("config.json")
        DockerConfig.of("a.io", basic("file")).write(file)

        val chained = CredentialProvider.chain(
            CredentialProvider.fromDockerConfig(dir.resolve("missing.json")),
            CredentialProvider.fromDockerConfig(file),
            CredentialProvider.of(basic("fallback")),
        )

        assertThat(chained.credentials(Registry("a.io"))).isEqualTo(basic("file"))
        assertThat(chained.credentials(Registry("b.io"))).isEqualTo(basic("fallback"))
        assertThat(CredentialProvider.dockerConfig()).isInstanceOf(DockerConfigCredentialProvider::class.java)
    }

    private class MutableClock : Clock() {
        @Volatile
        var now: Instant = Instant.parse("2026-01-01T00:00:00Z")

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }
}
