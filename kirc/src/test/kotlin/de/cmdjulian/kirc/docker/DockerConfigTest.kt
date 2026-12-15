package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Registry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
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
        // a Docker Hub registry under any of its names, in any case, matches every Docker Hub key
        "docker.io, registry-1.docker.io, true",
        "https://index.docker.io/v1/, registry-1.docker.io, true",
        "https://index.docker.io/v1/, Docker.io, true",
        "docker.io, Index.Docker.io, true",
        "registry-1.docker.io, REGISTRY-1.docker.io, true",
        // no match
        "https://index.docker.io/v1/, ghcr.io, false",
        "host:5000, host, false",
        "host, host:5000, false",
        "ftp://host:5000, host:5000, false",
        "ghcr.io, gcr.io, false",
        "https://index.docker.io/v1/, docker.io.example.com, false",
    )
    fun `auths keys are matched exactly, then by host name`(key: String, registry: String, matches: Boolean) {
        val entry = configWithKey(key).authEntry(Registry(registry))

        if (matches) {
            entry?.credentials() shouldBe Credentials.Basic("user", "pass")
        } else {
            entry.shouldBeNull()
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

        config.authEntry(Registry("ghcr.io"))!!.username shouldBe "exact"
        config.authEntry(Registry.DOCKER_HUB)!!.username shouldBe "hub"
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

        config.credentialHelper(Registry("a.io")) shouldBe "ecr-login"
        config.credentialHelper(Registry.DOCKER_HUB) shouldBe "hub"
        config.credentialHelper(Registry("c.io")) shouldBe "legacy"
        config.credentialHelper(Registry("b.io")) shouldBe "desktop"
        config.credentialHelper(Registry("other.io")) shouldBe "desktop"
        // an empty helper selects auths explicitly
        config.credentialHelper(Registry("d.io")).shouldBeNull()

        val withoutStore = DockerConfig.parse("""{"credsStore":"","credHelpers":{"a.io":"x"}}""")
        withoutStore.credentialHelper(Registry("b.io")).shouldBeNull()
        DockerConfig.empty().credentialHelper(Registry("b.io")).shouldBeNull()
    }

    @Test
    fun `a login under any Docker Hub name is found and removed under every other one`() {
        val names = listOf("docker.io", "Docker.io", "index.docker.io", "registry-1.docker.io", "https://index.docker.io/v1/")
        val credentials = Credentials.Basic("user", "pass")

        for (login in names) {
            val config = DockerConfig.builder().auth(login, credentials).credHelper(login, "hub").build()
            for (lookup in names.filterNot { it.startsWith("https://") }) {
                config.authEntry(Registry(lookup))?.credentials() shouldBe credentials
                config.credentialHelper(Registry(lookup)) shouldBe "hub"
                val removed = config.toBuilder().removeAuth(lookup).build()
                removed.authEntry(Registry(lookup)).shouldBeNull()
                removed.auths.keys.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `registry keys are like Docker's`() {
        DockerConfig.registryKey(Registry.DOCKER_HUB) shouldBe "https://index.docker.io/v1/"
        DockerConfig.registryKey(Registry("index.docker.io")) shouldBe "https://index.docker.io/v1/"
        DockerConfig.registryKey(Registry("registry-1.docker.io")) shouldBe "https://index.docker.io/v1/"
        DockerConfig.registryKey(Registry("Docker.io")) shouldBe "https://index.docker.io/v1/"
        DockerConfig.registryKey(Registry("localhost:5000")) shouldBe "localhost:5000"
        DockerConfig.registryKey(Registry("[::1]:5000")) shouldBe "[::1]:5000"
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

        config.authEntry(Registry("a.io"))!!.credentials() shouldBe Credentials.Basic("user", "pa:ss:word")
        config.authEntry(Registry("b.io"))!!.credentials() shouldBe Credentials.Basic("user", "")
        config.authEntry(Registry("c.io"))!!.credentials() shouldBe Credentials.Basic("user", "secret")
        config.authEntry(Registry("d.io"))!!.credentials() shouldBe Credentials.Basic("user", "päss")
        config.authEntry(Registry("e.io"))!!.credentials() shouldBe Credentials.Basic("user", "pw!")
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

        config.authEntry(Registry("a.io"))!!.credentials() shouldBe Credentials.Basic("from-auth", "x")
        config.authEntry(Registry("b.io"))!!.credentials() shouldBe Credentials.Basic("field", "y")
        config.authEntry(Registry("c.io"))!!.credentials() shouldBe Credentials.Basic("field", "y")
        config.authEntry(Registry("d.io"))!!.credentials() shouldBe Credentials.Basic("go-style", "z")
    }

    @Test
    fun `invalid auth fields are clear exceptions without the secret`() {
        shouldThrow<CredentialsException> {
            DockerConfig.parse("""{"auths":{"a.io":{"auth":"not base64!secret"}}}""")
        }.message shouldBe "invalid Docker config: auths[\"a.io\"]: auth is not valid base64"
        shouldThrow<CredentialsException> {
            DockerConfig.parse("""{"auths":{"a.io":{"auth":"${b64("no-colon-secret")}"}}}""")
        }.message.shouldContain("auths[\"a.io\"]: auth must be base64 of \"username:password\"") shouldNotContain "secret"
        shouldThrow<CredentialsException> {
            DockerConfig.parse("""{"auths":{"a.io":{"auth":"${b64(":secret")}"}}}""")
        }.message shouldNotContain "secret"
    }

    @Test
    fun `malformed configs are clear exceptions without the content`() {
        fun fails(json: String, message: String) = shouldThrow<CredentialsException> { DockerConfig.parse(json) }.message shouldBe message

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

        config.authEntry(Registry("ghcr.io"))!!.credentials() shouldBe Credentials.Anonymous
        config.authEntry(Registry("a.io"))!!.credentials() shouldBe Credentials.Basic("u", "p")
    }

    @Test
    fun `a password needs a user name`() {
        shouldThrow<IllegalArgumentException> {
            DockerConfig.of("ghcr.io", Credentials.Basic("", "tok"))
        }.message shouldBe "a password needs a user name"
        shouldThrow<IllegalArgumentException> { AuthEntry(null, "tok", null, null, null) }
        // separate fields: the unusable password is dropped
        DockerConfig.parse("""{"auths":{"a.io":{"password":"tok"}}}""").auths.getValue("a.io") shouldBe
            AuthEntry(null, null, null, null, null)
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

        config.authEntry(Registry("a.io"))!!.credentials() shouldBe Credentials.IdentityToken("user", "refresh")
        config.authEntry(Registry("b.io"))!!.credentials() shouldBe Credentials.IdentityToken("refresh")
        config.authEntry(Registry("c.io"))!!.credentials() shouldBe Credentials.RegistryToken("bearer")
        config.authEntry(Registry("d.io"))!!.credentials() shouldBe Credentials.Anonymous
        config.authEntry(Registry("e.io"))!!.credentials() shouldBe Credentials.Anonymous
        config.authEntry(Registry("f.io"))!!.credentials() shouldBe Credentials.Anonymous
    }

    @Test
    fun `secrets are masked`() {
        val entry = AuthEntry("user", "s3cret", "id-s3cret", "reg-s3cret", "me@example.com")
        val config = DockerConfig.of("ghcr.io", Credentials.Basic("user", "s3cret"))

        entry.toString().shouldNotContain("s3cret").shouldContain("user") shouldContain "me@example.com"
        config.toString().shouldNotContain("s3cret") shouldContain "ghcr.io"
        Credentials.IdentityToken("user", "s3cret").toString() shouldBe "IdentityToken(username=user, token=****)"
    }

    @Test
    fun `empty input is an empty config`() {
        DockerConfig.parse("") shouldBe DockerConfig.empty()
        DockerConfig.parse("{}") shouldBe DockerConfig.empty()
        DockerConfig.parse("""{"auths":null}""").isEmpty.shouldBeTrue()
        DockerConfig.empty().authEntry(Registry.DOCKER_HUB).shouldBeNull()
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

        config.toJson() shouldBe """{"auths":{""" +
            """"anon.io":{},""" +
            """"ghcr.io":{"auth":"${b64("gh-user:")}","identitytoken":"refresh"},""" +
            """"https://index.docker.io/v1/":{"auth":"${b64("hub-user:hub:pass")}"},""" +
            """"localhost:5000":{"registrytoken":"bearer"},""" +
            """"quay.io":{"auth":"${b64("q:p")}","email":"me@example.com"}},""" +
            """"credsStore":"pass",""" +
            """"credHelpers":{"123.dkr.ecr.eu-central-1.amazonaws.com":"ecr-login","https://index.docker.io/v1/":"desktop"}}"""
    }

    @Test
    fun `writes Kubernetes and Kaniko configs`() {
        val config = DockerConfig.of(
            mapOf(
                "registry-1.docker.io" to Credentials.Basic("user", "pass"),
                "https://registry.example.com:8443/" to Credentials.Basic("ci", "token"),
            ),
        )

        config.toJson() shouldBe
            """{"auths":{"https://index.docker.io/v1/":{"auth":"dXNlcjpwYXNz"},"registry.example.com:8443":{"auth":"Y2k6dG9rZW4="}}}"""
        config.toJson(true) shouldBe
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
            """.trimIndent()
        DockerConfig.empty().toJson() shouldBe """{"auths":{}}"""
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
        DockerConfig.normalizeKey(key) shouldBe normalized
    }

    // Found by DockerConfigPropertyTest: whitespace around the key was trimmed, whitespace before the path was not, so a
    // normalized key (`ghcr.io\t`) normalized again to another one (`ghcr.io`).
    @ParameterizedTest
    @CsvSource("'ghcr.io /v2/', ghcr.io", "'http:// ghcr.io', ghcr.io", "'cos\t/..tDr', cos")
    fun `whitespace around the host name is trimmed, so normalizing is idempotent`(key: String, normalized: String) {
        DockerConfig.normalizeKey(key) shouldBe normalized
        DockerConfig.normalizeKey(normalized) shouldBe normalized
    }

    @Test
    fun `keys without host are rejected`() {
        shouldThrow<IllegalArgumentException> { DockerConfig.normalizeKey("https://") }
        shouldThrow<IllegalArgumentException> { DockerConfig.normalizeKey("") }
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

        config.extra.keys.toList().shouldContainExactly("currentContext", "proxies", "plugins")
        DockerConfig.parse(written) shouldBe config
        Json.parseToJsonElement(written) shouldBe Json.parseToJsonElement(original)
        DockerConfig.parse(config.toJson(true)) shouldBe config
        config.toBuilder().build() shouldBe config
    }

    @Test
    fun `toBuilder keeps legacy keys, added keys are normalized`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "https://index.docker.io/v1/":{"auth":"${b64("canonical:x")}"},
                 "docker.io":{"auth":"${b64("podman:y")}"},
                 "https://quay.io/v1/":{"auth":"${b64("legacy:z")}"}
               },"credHelpers":{"https://gcr.io":"gcloud"},"currentContext":"default"}""",
        )

        val rewritten = config.toBuilder()
            .removeAuth("nothing.io")
            .auth("https://ghcr.io/v2/", "gh", "token")
            .extra("experimental", JsonPrimitive("enabled"))
            .build()

        rewritten.auths.keys.shouldContainExactlyInAnyOrder("https://index.docker.io/v1/", "docker.io", "https://quay.io/v1/", "ghcr.io")
        rewritten.authEntry(Registry.DOCKER_HUB)!!.username shouldBe "canonical"
        rewritten.credHelpers shouldBe mapOf("https://gcr.io" to "gcloud")
        rewritten.extra.keys.toList().shouldContainExactly("currentContext", "experimental")
        val edited = rewritten.toBuilder().extra("auths", JsonPrimitive("ignored")).extra("currentContext", null).build()
        edited.extra.keys.shouldContainExactly("experimental")
    }

    @Test
    fun `toBuilder keeps keys without host name as they are`() {
        val config = DockerConfig.parse("""{"auths":{"":{},"https://":{"auth":"${b64("u:p")}"},"docker.io":{}},"credHelpers":{"":"x"}}""")

        val rewritten = config.toBuilder().build()

        rewritten.auths.keys.shouldContainExactlyInAnyOrder("", "https://", "docker.io")
        rewritten.credHelpers shouldBe mapOf("" to "x")
        DockerConfig.parse(rewritten.toJson()) shouldBe rewritten
    }

    // V127: toBuilder collapsed podman's per-namespace keys (`quay.io/org-a`, `quay.io/org-b`) into one host key.
    @Test
    fun `toBuilder keeps every key as it is, so podman namespace keys survive a rewrite`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "quay.io/org-a":{"auth":"${b64("robot-a:x")}"},
                 "quay.io/org-b":{"auth":"${b64("robot-b:y")}"},
                 "docker.io":{"auth":"${b64("podman:z")}"}
               },"credHelpers":{"https://gcr.io":"gcloud","quay.io/org-a":"vault"}}""",
        )

        val rewritten = config.toBuilder().auth("https://ghcr.io/v2/", "gh", "token").build()

        rewritten.auths.keys.shouldContainExactlyInAnyOrder("quay.io/org-a", "quay.io/org-b", "docker.io", "ghcr.io")
        rewritten.auths.getValue("quay.io/org-a").username shouldBe "robot-a"
        rewritten.auths.getValue("quay.io/org-b").username shouldBe "robot-b"
        rewritten.credHelpers shouldBe mapOf("https://gcr.io" to "gcloud", "quay.io/org-a" to "vault")
    }

    // V130: removeAuth removed only the exact normalized key, while lookups match host names ignoring case.
    @Test
    fun `removeAuth removes every entry the lookup finds for the registry`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "GHCR.io":{"auth":"${b64("upper:x")}"},
                 "https://ghcr.io/v2/":{"auth":"${b64("legacy:x")}"},
                 "gcr.io":{"auth":"${b64("other:x")}"},
                 "docker.io":{"auth":"${b64("podman:x")}"},
                 "Registry-1.Docker.io":{"auth":"${b64("api:x")}"},
                 "https://index.docker.io/v1/":{"auth":"${b64("hub:x")}"}
               }}""",
        )

        val withoutGhcr = config.toBuilder().removeAuth("ghcr.io").build()
        withoutGhcr.authEntry(Registry("ghcr.io")).shouldBeNull()
        withoutGhcr.auths.keys.shouldContainExactlyInAnyOrder("gcr.io", "docker.io", "Registry-1.Docker.io", "https://index.docker.io/v1/")

        val withoutHub = config.toBuilder().removeAuth("https://index.docker.io/v1/").build()
        withoutHub.authEntry(Registry.DOCKER_HUB).shouldBeNull()
        withoutHub.auths.keys.shouldContainExactlyInAnyOrder("GHCR.io", "https://ghcr.io/v2/", "gcr.io")
    }

    // W05: removeAuth("quay.io") also removed podman's namespace keys, so `kirc login quay.io` erased them.
    @Test
    fun `removeAuth of a host keeps podman namespace keys below it`() {
        val config = DockerConfig.parse(
            """{"auths":{
                 "quay.io/org-a":{"auth":"${b64("robot-a:x")}"},
                 "quay.io/org-b":{"auth":"${b64("robot-b:y")}"},
                 "Quay.io":{"auth":"${b64("upper:x")}"},
                 "https://quay.io/v1/":{"auth":"${b64("legacy:x")}"},
                 "https://quay.io/v2":{"auth":"${b64("legacy2:x")}"},
                 "quay.io/":{"auth":"${b64("slash:x")}"},
                 "docker.io/library":{"auth":"${b64("ns:x")}"},
                 "docker.io":{"auth":"${b64("podman:x")}"}
               }}""",
        )

        val withoutQuay = config.toBuilder().removeAuth("quay.io").build()
        withoutQuay.auths.keys.shouldContainExactlyInAnyOrder("quay.io/org-a", "quay.io/org-b", "docker.io/library", "docker.io")

        val withoutHub = config.toBuilder().removeAuth("https://index.docker.io/v1/").build()
        withoutHub.auths.keys.shouldContainExactlyInAnyOrder(
            "quay.io/org-a",
            "quay.io/org-b",
            "Quay.io",
            "https://quay.io/v1/",
            "https://quay.io/v2",
            "quay.io/",
            "docker.io/library",
        )

        // A namespace key itself is still removed when asked for.
        config.toBuilder().removeAuth("quay.io/org-a").build().auths.containsKey("quay.io/org-a") shouldBe false
    }

    // V126: removeAuth threw for keys without a host name, which toBuilder keeps, so `logout --all` could not clear them.
    @Test
    fun `removeAuth removes keys without host name instead of throwing`() {
        val config = DockerConfig.parse("""{"auths":{"":{},"https://":{"auth":"${b64("u:p")}"},"ghcr.io":{}}}""")

        val builder = config.toBuilder()
        config.auths.keys.forEach(builder::removeAuth)

        builder.build().auths.keys.shouldBeEmpty()
    }

    @Test
    fun `is a kotlinx serializable type`() {
        val config = DockerConfig.of("ghcr.io", Credentials.Basic("u", "p"))

        val json = Json.encodeToString(DockerConfig.serializer(), config)

        json shouldBe config.toJson()
        Json.decodeFromString(DockerConfig.serializer(), json) shouldBe config
    }

    @Test
    fun `writes files atomically and readable for the owner only`(@TempDir dir: Path) {
        val path = dir.resolve("nested/.docker/config.json")
        val config = DockerConfig.of("ghcr.io", Credentials.Basic("u", "p"))

        config.write(path)
        DockerConfig.of("quay.io", Credentials.Basic("q", "p")).write(path)

        DockerConfig.load(path).auths.keys.shouldContainExactly("quay.io")
        Files.readString(path).shouldStartWith("{\n\t\"auths\": {") shouldEndWith "}\n"
        Files.list(path.parent).use { it.map { p -> p.fileName.toString() }.toList() }.shouldContainExactly("config.json")
        if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path)) shouldBe "rw-------"
        }
    }

    @Test
    fun `writing keeps the permissions of an existing file and follows symbolic links`(@TempDir dir: Path) {
        if (!dir.fileSystem.supportedFileAttributeViews().contains("posix")) return
        val real = dir.resolve("dotfiles/config.json")
        DockerConfig.of("a.io", Credentials.Basic("a", "p")).write(real)
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rw-r-----"))
        val link = Files.createDirectories(dir.resolve(".docker")).resolve("config.json")
        Files.createSymbolicLink(link, Path.of("../dotfiles/config.json"))

        DockerConfig.of("b.io", Credentials.Basic("b", "p")).write(link)

        Files.isSymbolicLink(link).shouldBeTrue()
        DockerConfig.load(real).auths.keys.shouldContainExactly("b.io")
        PosixFilePermissions.toString(Files.getPosixFilePermissions(real)) shouldBe "rw-r-----"
        Files.list(link.parent).use { it.count() } shouldBe 1
    }

    // V129: write followed one symbolic link only and replaced an intermediate link of a chain by a regular file.
    @Test
    fun `writing follows a chain of symbolic links to the real file`(@TempDir dir: Path) {
        if (!dir.fileSystem.supportedFileAttributeViews().contains("posix")) return
        val real = dir.resolve("dotfiles/docker/config.json")
        DockerConfig.of("a.io", Credentials.Basic("a", "p")).write(real)
        val middle = Files.createDirectories(dir.resolve("links")).resolve("config.json")
        Files.createSymbolicLink(middle, Path.of("../dotfiles/docker/config.json"))
        val link = Files.createDirectories(dir.resolve(".docker")).resolve("config.json")
        Files.createSymbolicLink(link, Path.of("../links/config.json"))

        DockerConfig.of("b.io", Credentials.Basic("b", "p")).write(link)

        Files.isSymbolicLink(link).shouldBeTrue()
        Files.isSymbolicLink(middle).shouldBeTrue()
        DockerConfig.load(real).auths.keys.shouldContainExactly("b.io")
    }

    // V129: a link chain without end is an IOException after a bounded number of hops.
    @Test
    fun `writing through a symbolic link loop fails instead of spinning`(@TempDir dir: Path) {
        val a = dir.resolve("a.json")
        val b = dir.resolve("b.json")
        Files.createSymbolicLink(a, b.fileName)
        Files.createSymbolicLink(b, a.fileName)

        shouldThrow<IOException> { DockerConfig.of("b.io", Credentials.Basic("b", "p")).write(a) }
    }

    // ------------------------------------------------------------------------------------------------- locations

    @Test
    fun `missing files are empty configs, unreadable ones fail`(@TempDir dir: Path) {
        DockerConfig.load(dir.resolve("missing.json")) shouldBe DockerConfig.empty()
        shouldThrow<CredentialsException> { DockerConfig.load(dir) }
        Files.writeString(dir.resolve("broken.json"), "{secret")
        shouldThrow<CredentialsException> {
            DockerConfig.load(dir.resolve("broken.json"))
        }.message shouldBe "${dir.resolve("broken.json")} is not valid JSON"
    }

    @Test
    fun `DOCKER_AUTH_CONFIG wins over DOCKER_CONFIG, which replaces the home directory`(@TempDir dir: Path) {
        val home = dir.resolve("home")
        DockerConfig.of("home.io", Credentials.Basic("h", "p")).write(home.resolve(".docker/config.json"))
        DockerConfig.of("custom.io", Credentials.Basic("c", "p")).write(dir.resolve("custom/config.json"))
        val envJson = DockerConfig.of("env.io", Credentials.Basic("e", "p")).toJson()

        DockerConfig.load(emptyMap(), home).auths.keys.shouldContainExactly("home.io")
        DockerConfig.load(mapOf("DOCKER_CONFIG" to dir.resolve("custom").toString()), home).auths.keys.shouldContainExactly("custom.io")
        DockerConfig.load(mapOf("DOCKER_CONFIG" to dir.resolve("missing").toString()), home) shouldBe DockerConfig.empty()
        DockerConfig.load(mapOf("DOCKER_CONFIG" to "", "DOCKER_AUTH_CONFIG" to " "), home).auths.keys.shouldContainExactly("home.io")
        val custom = mapOf("DOCKER_CONFIG" to dir.resolve("custom").toString(), "DOCKER_AUTH_CONFIG" to envJson)
        DockerConfig.load(custom, home).auths.keys.shouldContainExactly("env.io")
        shouldThrow<CredentialsException> {
            DockerConfig.load(mapOf("DOCKER_AUTH_CONFIG" to "{secret"), home)
        }.message shouldBe "DOCKER_AUTH_CONFIG is not valid JSON"
    }

    @Test
    fun `config locations`() {
        val home = Path.of("/home/u")

        DockerConfig.configFile(emptyMap(), home) shouldBe Path.of("/home/u/.docker/config.json")
        DockerConfig.configFile(mapOf("DOCKER_CONFIG" to "/etc/docker-ci"), home) shouldBe Path.of("/etc/docker-ci/config.json")
        DockerConfig.containersAuthFiles(emptyMap(), home) shouldBe listOf(Path.of("/home/u/.config/containers/auth.json"))
        DockerConfig.containersAuthFiles(mapOf("XDG_RUNTIME_DIR" to "/run/user/1000"), home) shouldBe listOf(
            Path.of("/run/user/1000/containers/auth.json"),
            Path.of("/home/u/.config/containers/auth.json"),
        )
        val explicit = mapOf("XDG_RUNTIME_DIR" to "/run/user/1000", "REGISTRY_AUTH_FILE" to "/tmp/auth.json")
        DockerConfig.containersAuthFiles(explicit, home) shouldBe listOf(Path.of("/tmp/auth.json"))
        DockerConfig.containersAuthFiles(mapOf("XDG_CONFIG_HOME" to "/xdg"), home) shouldBe listOf(Path.of("/xdg/containers/auth.json"))
        DockerConfig.containersAuthFiles(mapOf("XDG_CONFIG_HOME" to ""), home) shouldBe
            listOf(Path.of("/home/u/.config/containers/auth.json"))
    }
}
