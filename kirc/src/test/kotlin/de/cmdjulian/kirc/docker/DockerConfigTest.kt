package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Registry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

class DockerConfigTest {
    private fun b64(value: String) = Base64.getEncoder().encodeToString(value.encodeToByteArray())

    private fun configWithKey(key: String) = DockerConfig.parse("""{"auths":{"$key":{"auth":"${b64("user:pass")}"}}}""")

    // ------------------------------------------------------------------------------------------------- lookup

    @ParameterizedTest(name = "key {0} for registry {1}: {2}")
    @CsvSource(
        // exact keys
        "https://index.docker.io/v1/, docker.io, true",
        "https://index.docker.io/v1/, index.docker.io, true",
        "ghcr.io, ghcr.io, true",
        "localhost:5000, localhost:5000, true",
        // normalized keys: scheme, path and trailing slash stripped
        "https://ghcr.io, ghcr.io, true",
        "https://ghcr.io/, ghcr.io, true",
        "http://host:5000/v2/, host:5000, true",
        "https://host:5000/v1/, host:5000, true",
        "host:5000/, host:5000, true",
        "GHCR.io, ghcr.io, true",
        // Docker Hub under its other names (podman writes docker.io)
        "docker.io, docker.io, true",
        "index.docker.io, docker.io, true",
        "https://index.docker.io/v1, docker.io, true",
        "registry-1.docker.io, docker.io, true",
        "https://registry-1.docker.io/v2/, docker.io, true",
        // no match
        "https://index.docker.io/v1/, ghcr.io, false",
        "host:5000, host, false",
        "host, host:5000, false",
        "ftp://host:5000, host:5000, false",
        "ghcr.io, gcr.io, false",
        "docker.io, registry-1.docker.io, false",
        "https://index.docker.io/v1/, registry-1.docker.io, false",
    )
    fun `auths keys are matched exactly, then by host name`(key: String, registry: String, matches: Boolean) {
        val entry = configWithKey(key).authEntry(Registry(registry))

        if (matches) {
            assertThat(entry?.credentials()).isEqualTo(Credentials.Basic("user", "pass"))
        } else {
            assertThat(entry).isNull()
        }
    }

    @Test
    fun `an exact key wins over a normalized one`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "https://ghcr.io/":{"auth":"${b64("legacy:x")}"},
                 "ghcr.io":{"auth":"${b64("exact:y")}"},
                 "docker.io":{"auth":"${b64("podman:z")}"},
                 "https://index.docker.io/v1/":{"auth":"${b64("hub:w")}"}
               }}""",
        )

        assertThat(config.authEntry(Registry("ghcr.io"))!!.username).isEqualTo("exact")
        assertThat(config.authEntry(Registry.DOCKER_HUB)!!.username).isEqualTo("hub")
    }

    @Test
    fun `credHelpers win over credsStore, which wins over auths`() {
        val config = DockerConfig.parse(
            """{
                 "auths":{"a.io":{"auth":"${b64("u:p")}"},"b.io":{},"c.io":{}},
                 "credsStore":"desktop",
                 "credHelpers":{"a.io":"ecr-login","https://index.docker.io/v1/":"hub","https://c.io/v2/":"legacy","d.io":""}
               }""",
        )

        assertThat(config.credentialHelper(Registry("a.io"))).isEqualTo("ecr-login")
        assertThat(config.credentialHelper(Registry.DOCKER_HUB)).isEqualTo("hub")
        assertThat(config.credentialHelper(Registry("c.io"))).isEqualTo("legacy")
        assertThat(config.credentialHelper(Registry("b.io"))).isEqualTo("desktop")
        assertThat(config.credentialHelper(Registry("other.io"))).isEqualTo("desktop")
        // an empty helper selects auths explicitly
        assertThat(config.credentialHelper(Registry("d.io"))).isNull()

        val withoutStore = DockerConfig.parse("""{"credsStore":"","credHelpers":{"a.io":"x"}}""")
        assertThat(withoutStore.credentialHelper(Registry("b.io"))).isNull()
        assertThat(DockerConfig.empty().credentialHelper(Registry("b.io"))).isNull()
    }

    @Test
    fun `registry keys are like Docker's`() {
        assertThat(DockerConfig.registryKey(Registry.DOCKER_HUB)).isEqualTo("https://index.docker.io/v1/")
        assertThat(DockerConfig.registryKey(Registry("index.docker.io"))).isEqualTo("https://index.docker.io/v1/")
        assertThat(DockerConfig.registryKey(Registry("localhost:5000"))).isEqualTo("localhost:5000")
        assertThat(DockerConfig.registryKey(Registry("[::1]:5000"))).isEqualTo("[::1]:5000")
    }

    // ------------------------------------------------------------------------------------------------- entries

    @Test
    fun `auth is split at the first colon`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "a.io":{"auth":"${b64("user:pa:ss:word")}"},
                 "b.io":{"auth":"${b64("user:")}"},
                 "c.io":{"auth":"${b64("user:secret\u0000\u0000")}"},
                 "d.io":{"auth":"${b64("user:päss")}\n"},
                 "e.io":{"auth":"${b64("user:pw!").trimEnd('=')}"}
               }}""",
        )

        assertThat(config.authEntry(Registry("a.io"))!!.credentials()).isEqualTo(Credentials.Basic("user", "pa:ss:word"))
        assertThat(config.authEntry(Registry("b.io"))!!.credentials()).isEqualTo(Credentials.Basic("user", ""))
        assertThat(config.authEntry(Registry("c.io"))!!.credentials()).isEqualTo(Credentials.Basic("user", "secret"))
        assertThat(config.authEntry(Registry("d.io"))!!.credentials()).isEqualTo(Credentials.Basic("user", "päss"))
        assertThat(config.authEntry(Registry("e.io"))!!.credentials()).isEqualTo(Credentials.Basic("user", "pw!"))
    }

    @Test
    fun `auth wins over username and password, which are used without it`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "a.io":{"auth":"${b64("from-auth:x")}","username":"field","password":"y"},
                 "b.io":{"username":"field","password":"y"},
                 "c.io":{"auth":"","username":"field","password":"y"},
                 "d.io":{"Username":"go-style","PASSWORD":"z","unknown":42}
               }}""",
        )

        assertThat(config.authEntry(Registry("a.io"))!!.credentials()).isEqualTo(Credentials.Basic("from-auth", "x"))
        assertThat(config.authEntry(Registry("b.io"))!!.credentials()).isEqualTo(Credentials.Basic("field", "y"))
        assertThat(config.authEntry(Registry("c.io"))!!.credentials()).isEqualTo(Credentials.Basic("field", "y"))
        assertThat(config.authEntry(Registry("d.io"))!!.credentials()).isEqualTo(Credentials.Basic("go-style", "z"))
    }

    @Test
    fun `invalid auth fields are clear exceptions without the secret`() {
        assertThatThrownBy { DockerConfig.parse("""{"auths":{"a.io":{"auth":"not base64!secret"}}}""") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("invalid Docker config: auths[\"a.io\"]: auth is not valid base64")
        assertThatThrownBy { DockerConfig.parse("""{"auths":{"a.io":{"auth":"${b64("no-colon-secret")}"}}}""") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessageContaining("auths[\"a.io\"]: auth must be base64 of \"username:password\"")
            .hasMessageNotContaining("secret")
        assertThatThrownBy { DockerConfig.parse("""{"auths":{"a.io":{"auth":"${b64(":secret")}"}}}""") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessageNotContaining("secret")
    }

    @Test
    fun `malformed configs are clear exceptions without the content`() {
        fun fails(json: String, message: String) =
            assertThatThrownBy { DockerConfig.parse(json) }.isInstanceOf(CredentialsException::class.java).hasMessage(message)

        fails("""{"auths":{"a.io":{"auth":"secret""", "Docker config is not valid JSON")
        fails("[]", "invalid Docker config: not a JSON object")
        fails("""{"auths":[]}""", "invalid Docker config: auths is not an object")
        fails("""{"auths":{"a.io":"secret"}}""", "invalid Docker config: auths[\"a.io\"]: not an object")
        fails("""{"auths":{"a.io":{"password":1}}}""", "invalid Docker config: auths[\"a.io\"]: password is not a string")
        fails("""{"credsStore":1}""", "invalid Docker config: credsStore is not a string")
        fails("""{"credHelpers":{"a.io":true}}""", "invalid Docker config: credHelpers[\"a.io\"] is not a string")
        fails("""{"credHelpers":"x"}""", "invalid Docker config: credHelpers is not an object")
    }

    @Test
    fun `null entries are empty, like Go decodes them`() {
        val config = DockerConfig.parse("""{"auths":{"ghcr.io":null,"a.io":{"auth":"${b64("u:p")}"}}}""")

        assertThat(config.authEntry(Registry("ghcr.io"))!!.credentials()).isEqualTo(Credentials.Anonymous)
        assertThat(config.authEntry(Registry("a.io"))!!.credentials()).isEqualTo(Credentials.Basic("u", "p"))
    }

    @Test
    fun `a password needs a user name`() {
        assertThatThrownBy { DockerConfig.of("ghcr.io", Credentials.Basic("", "tok")) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessage("a password needs a user name")
        assertThatThrownBy { AuthEntry(null, "tok", null, null, null) }.isInstanceOf(IllegalArgumentException::class.java)
        // separate fields: the unusable password is dropped
        assertThat(DockerConfig.parse("""{"auths":{"a.io":{"password":"tok"}}}""").auths.getValue("a.io"))
            .isEqualTo(AuthEntry(null, null, null, null, null))
    }

    @Test
    fun `identity and registry tokens`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "a.io":{"auth":"${b64("user:")}","identitytoken":"refresh"},
                 "b.io":{"identitytoken":"refresh"},
                 "c.io":{"registrytoken":"bearer","identitytoken":"refresh","auth":"${b64("u:p")}"},
                 "d.io":{},
                 "e.io":{"email":"me@example.com","auth":null},
                 "f.io":{"password":"no-user"}
               }}""",
        )

        assertThat(config.authEntry(Registry("a.io"))!!.credentials()).isEqualTo(Credentials.IdentityToken("user", "refresh"))
        assertThat(config.authEntry(Registry("b.io"))!!.credentials()).isEqualTo(Credentials.IdentityToken("refresh"))
        assertThat(config.authEntry(Registry("c.io"))!!.credentials()).isEqualTo(Credentials.RegistryToken("bearer"))
        assertThat(config.authEntry(Registry("d.io"))!!.credentials()).isEqualTo(Credentials.Anonymous)
        assertThat(config.authEntry(Registry("e.io"))!!.credentials()).isEqualTo(Credentials.Anonymous)
        assertThat(config.authEntry(Registry("f.io"))!!.credentials()).isEqualTo(Credentials.Anonymous)
    }

    @Test
    fun `secrets are masked`() {
        val entry = AuthEntry("user", "s3cret", "id-s3cret", "reg-s3cret", "me@example.com")
        val config = DockerConfig.of("ghcr.io", Credentials.Basic("user", "s3cret"))

        assertThat(entry.toString()).doesNotContain("s3cret").contains("user", "me@example.com")
        assertThat(config.toString()).doesNotContain("s3cret").contains("ghcr.io")
        assertThat(Credentials.IdentityToken("user", "s3cret").toString()).isEqualTo("IdentityToken(username=user, token=****)")
    }

    @Test
    fun `empty input is an empty config`() {
        assertThat(DockerConfig.parse("")).isEqualTo(DockerConfig.empty())
        assertThat(DockerConfig.parse("{}")).isEqualTo(DockerConfig.empty())
        assertThat(DockerConfig.parse("""{"auths":null}""").isEmpty).isTrue()
        assertThat(DockerConfig.empty().authEntry(Registry.DOCKER_HUB)).isNull()
    }

    // ------------------------------------------------------------------------------------------------- writer

    @Test
    fun `writes canonical JSON`() {
        val config = DockerConfig.builder()
            .auth("docker.io", "hub-user", "hub:pass")
            .auth("https://ghcr.io/v2/", Credentials.IdentityToken("gh-user", "refresh"))
            .auth(Registry("localhost:5000"), Credentials.RegistryToken("bearer"))
            .auth("quay.io", AuthEntry.of(Credentials.Basic("q", "p"), "me@example.com"))
            .auth("anon.io", Credentials.Anonymous)
            .credHelper("index.docker.io", "desktop")
            .credHelper("123.dkr.ecr.eu-central-1.amazonaws.com", "ecr-login")
            .credsStore("pass")
            .build()

        assertThat(config.toJson()).isEqualTo(
            """{"auths":{""" +
                """"anon.io":{},""" +
                """"ghcr.io":{"auth":"${b64("gh-user:")}","identitytoken":"refresh"},""" +
                """"https://index.docker.io/v1/":{"auth":"${b64("hub-user:hub:pass")}"},""" +
                """"localhost:5000":{"registrytoken":"bearer"},""" +
                """"quay.io":{"auth":"${b64("q:p")}","email":"me@example.com"}},""" +
                """"credsStore":"pass",""" +
                """"credHelpers":{"123.dkr.ecr.eu-central-1.amazonaws.com":"ecr-login","https://index.docker.io/v1/":"desktop"}}""",
        )
    }

    @Test
    fun `writes Kubernetes and Kaniko configs`() {
        val config = DockerConfig.of(
            mapOf(
                "registry-1.docker.io" to Credentials.Basic("user", "pass"),
                "https://registry.example.com:8443/" to Credentials.Basic("ci", "token"),
            ),
        )

        assertThat(config.toJson()).isEqualTo(
            """{"auths":{"https://index.docker.io/v1/":{"auth":"dXNlcjpwYXNz"},"registry.example.com:8443":{"auth":"Y2k6dG9rZW4="}}}""",
        )
        assertThat(config.toJson(true)).isEqualTo(
            """
            {
            	"auths": {
            		"https://index.docker.io/v1/": {
            			"auth": "dXNlcjpwYXNz"
            		},
            		"registry.example.com:8443": {
            			"auth": "Y2k6dG9rZW4="
            		}
            	}
            }
            """.trimIndent(),
        )
        assertThat(DockerConfig.empty().toJson()).isEqualTo("""{"auths":{}}""")
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "docker.io, https://index.docker.io/v1/",
        "index.docker.io, https://index.docker.io/v1/",
        "registry-1.docker.io, https://index.docker.io/v1/",
        "https://index.docker.io/v1/, https://index.docker.io/v1/",
        "https://index.docker.io/v1, https://index.docker.io/v1/",
        "https://registry-1.docker.io/v2/, https://index.docker.io/v1/",
        "Docker.IO, https://index.docker.io/v1/",
        "ghcr.io, ghcr.io",
        "https://ghcr.io, ghcr.io",
        "http://localhost:5000/v2/, localhost:5000",
        "quay.io/org/repo, quay.io",
        "' ghcr.io ', ghcr.io",
    )
    fun `keys are normalized`(key: String, normalized: String) {
        assertThat(DockerConfig.normalizeKey(key)).isEqualTo(normalized)
    }

    @Test
    fun `keys without host are rejected`() {
        assertThatThrownBy { DockerConfig.normalizeKey("https://") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { DockerConfig.normalizeKey("") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `round trips, keeping unknown top-level fields`() {
        val original = """
            {
              "auths": {
                "https://index.docker.io/v1/": {"auth": "${b64("user:pass")}", "email": "me@example.com"},
                "ghcr.io": {"auth": "${b64("gh:token")}", "identitytoken": "refresh"}
              },
              "credsStore": "desktop",
              "credHelpers": {"gcr.io": "gcloud"},
              "currentContext": "colima",
              "proxies": {"default": {"httpProxy": "http://proxy:3128"}},
              "plugins": {"-x-cli-hints": {"enabled": "true"}}
            }
        """.trimIndent()

        val config = DockerConfig.parse(original)
        val written = config.toJson()

        assertThat(config.extra.keys).containsExactly("currentContext", "proxies", "plugins")
        assertThat(DockerConfig.parse(written)).isEqualTo(config)
        assertThat(Json.parseToJsonElement(written)).isEqualTo(Json.parseToJsonElement(original))
        assertThat(DockerConfig.parse(config.toJson(true))).isEqualTo(config)
        assertThat(config.toBuilder().build()).isEqualTo(config)
    }

    @Test
    fun `toBuilder normalizes legacy keys, canonical keys win`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "https://index.docker.io/v1/":{"auth":"${b64("canonical:x")}"},
                 "docker.io":{"auth":"${b64("podman:y")}"},
                 "https://quay.io/v1/":{"auth":"${b64("legacy:z")}"}
               },"credHelpers":{"https://gcr.io":"gcloud"},"currentContext":"default"}""",
        )

        val rewritten = config.toBuilder().removeAuth("nothing.io").extra("experimental", JsonPrimitive("enabled")).build()

        assertThat(rewritten.auths.keys).containsExactlyInAnyOrder("https://index.docker.io/v1/", "quay.io")
        assertThat(rewritten.auths.getValue("https://index.docker.io/v1/").username).isEqualTo("canonical")
        assertThat(rewritten.credHelpers).containsExactly(java.util.Map.entry("gcr.io", "gcloud"))
        assertThat(rewritten.extra.keys).containsExactly("currentContext", "experimental")
        assertThat(rewritten.toBuilder().extra("auths", JsonPrimitive("ignored")).extra("currentContext", null).build().extra.keys)
            .containsExactly("experimental")
    }

    @Test
    fun `toBuilder keeps keys without host name as they are`() {
        val config = DockerConfig.parse("""{"auths":{"":{},"https://":{"auth":"${b64("u:p")}"},"docker.io":{}},"credHelpers":{"":"x"}}""")

        val rewritten = config.toBuilder().build()

        assertThat(rewritten.auths.keys).containsExactlyInAnyOrder("", "https://", "https://index.docker.io/v1/")
        assertThat(rewritten.credHelpers).containsExactly(java.util.Map.entry("", "x"))
        assertThat(DockerConfig.parse(rewritten.toJson())).isEqualTo(rewritten)
    }

    @Test
    fun `is a kotlinx serializable type`() {
        val config = DockerConfig.of("ghcr.io", Credentials.Basic("u", "p"))

        val json = Json.encodeToString(DockerConfig.serializer(), config)

        assertThat(json).isEqualTo(config.toJson())
        assertThat(Json.decodeFromString(DockerConfig.serializer(), json)).isEqualTo(config)
    }

    @Test
    fun `writes files atomically and readable for the owner only`(@TempDir dir: Path) {
        val path = dir.resolve("nested/.docker/config.json")
        val config = DockerConfig.of("ghcr.io", Credentials.Basic("u", "p"))

        config.write(path)
        DockerConfig.of("quay.io", Credentials.Basic("q", "p")).write(path)

        assertThat(DockerConfig.load(path).auths.keys).containsExactly("quay.io")
        assertThat(Files.readString(path)).startsWith("{\n\t\"auths\": {").endsWith("}\n")
        assertThat(Files.list(path.parent).use { it.map { p -> p.fileName.toString() }.toList() }).containsExactly("config.json")
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path))).isEqualTo("rw-------")
        }
    }

    @Test
    fun `writing keeps the permissions of an existing file and follows symbolic links`(@TempDir dir: Path) {
        if (!dir.fileSystem.supportedFileAttributeViews().contains("posix")) return
        val real = dir.resolve("dotfiles/config.json")
        DockerConfig.of("a.io", Credentials.Basic("a", "p")).write(real)
        Files.setPosixFilePermissions(real, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"))
        val link = Files.createDirectories(dir.resolve(".docker")).resolve("config.json")
        Files.createSymbolicLink(link, Path.of("../dotfiles/config.json"))

        DockerConfig.of("b.io", Credentials.Basic("b", "p")).write(link)

        assertThat(Files.isSymbolicLink(link)).isTrue()
        assertThat(DockerConfig.load(real).auths.keys).containsExactly("b.io")
        assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(real))).isEqualTo("rw-r-----")
        assertThat(Files.list(link.parent).use { it.count() }).isEqualTo(1)
    }

    // ------------------------------------------------------------------------------------------------- locations

    @Test
    fun `missing files are empty configs, unreadable ones fail`(@TempDir dir: Path) {
        assertThat(DockerConfig.load(dir.resolve("missing.json"))).isEqualTo(DockerConfig.empty())
        assertThatThrownBy { DockerConfig.load(dir) }.isInstanceOf(CredentialsException::class.java)
        Files.writeString(dir.resolve("broken.json"), "{secret")
        assertThatThrownBy { DockerConfig.load(dir.resolve("broken.json")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("${dir.resolve("broken.json")} is not valid JSON")
    }

    @Test
    fun `DOCKER_AUTH_CONFIG wins over DOCKER_CONFIG, which replaces the home directory`(@TempDir dir: Path) {
        val home = dir.resolve("home")
        DockerConfig.of("home.io", Credentials.Basic("h", "p")).write(home.resolve(".docker/config.json"))
        DockerConfig.of("custom.io", Credentials.Basic("c", "p")).write(dir.resolve("custom/config.json"))
        val envJson = DockerConfig.of("env.io", Credentials.Basic("e", "p")).toJson()

        assertThat(DockerConfig.load(emptyMap(), home).auths.keys).containsExactly("home.io")
        assertThat(DockerConfig.load(mapOf("DOCKER_CONFIG" to dir.resolve("custom").toString()), home).auths.keys)
            .containsExactly("custom.io")
        assertThat(DockerConfig.load(mapOf("DOCKER_CONFIG" to dir.resolve("missing").toString()), home))
            .isEqualTo(DockerConfig.empty())
        assertThat(DockerConfig.load(mapOf("DOCKER_CONFIG" to "", "DOCKER_AUTH_CONFIG" to " "), home).auths.keys)
            .containsExactly("home.io")
        assertThat(DockerConfig.load(mapOf("DOCKER_CONFIG" to dir.resolve("custom").toString(), "DOCKER_AUTH_CONFIG" to envJson), home).auths.keys)
            .containsExactly("env.io")
        assertThatThrownBy { DockerConfig.load(mapOf("DOCKER_AUTH_CONFIG" to "{secret"), home) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("DOCKER_AUTH_CONFIG is not valid JSON")
    }

    @Test
    fun `config locations`() {
        val home = Path.of("/home/u")

        assertThat(DockerConfig.configFile(emptyMap(), home)).isEqualTo(Path.of("/home/u/.docker/config.json"))
        assertThat(DockerConfig.configFile(mapOf("DOCKER_CONFIG" to "/etc/docker-ci"), home)).isEqualTo(Path.of("/etc/docker-ci/config.json"))
        assertThat(DockerConfig.containersAuthFiles(emptyMap(), home)).containsExactly(Path.of("/home/u/.config/containers/auth.json"))
        assertThat(DockerConfig.containersAuthFiles(mapOf("XDG_RUNTIME_DIR" to "/run/user/1000"), home))
            .containsExactly(Path.of("/run/user/1000/containers/auth.json"), Path.of("/home/u/.config/containers/auth.json"))
        assertThat(DockerConfig.containersAuthFiles(mapOf("XDG_RUNTIME_DIR" to "/run/user/1000", "REGISTRY_AUTH_FILE" to "/tmp/auth.json"), home))
            .containsExactly(Path.of("/tmp/auth.json"))
        assertThat(DockerConfig.containersAuthFiles(mapOf("XDG_CONFIG_HOME" to "/xdg"), home)).containsExactly(Path.of("/xdg/containers/auth.json"))
        assertThat(DockerConfig.containersAuthFiles(mapOf("XDG_CONFIG_HOME" to ""), home)).containsExactly(Path.of("/home/u/.config/containers/auth.json"))
    }
}
