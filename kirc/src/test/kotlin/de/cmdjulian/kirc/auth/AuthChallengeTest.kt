package de.cmdjulian.kirc.auth

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

class AuthChallengeTest {
    @Test
    fun `toString names the scheme and parameters but never the token68 value`() {
        AuthChallenge("bearer", mapOf("realm" to "r")).toString() shouldBe "AuthChallenge(bearer, {realm=r})"
        AuthChallenge("negotiate", token68 = "c2VjcmV0").toString() shouldBe "AuthChallenge(negotiate, {}, token68)"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("headers")
    fun `parses WWW-Authenticate headers`(header: String, expected: List<*>) {
        AuthChallenge.parse(header) as List<*> shouldBe expected
    }

    @Test
    fun `challenges of several header values are concatenated`() {
        val parsed = AuthChallenge.parse(listOf("Basic realm=\"a\"", "Bearer realm=\"https://auth/token\",service=\"s\""))

        parsed.shouldContainExactly(
            bearerOrBasic("basic", "realm" to "a"),
            bearerOrBasic("bearer", "realm" to "https://auth/token", "service" to "s"),
        )
    }

    @Test
    fun `exposes realm, service, scope and error`() {
        val challenge = AuthChallenge.parse(
            "Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\"," +
                "scope=\"repository:samalba/my-app:pull,push\",error=\"insufficient_scope\"",
        ).single()

        challenge.realm shouldBe "https://auth.docker.io/token"
        challenge.service shouldBe "registry.docker.io"
        challenge.scope shouldBe "repository:samalba/my-app:pull,push"
        challenge.error shouldBe "insufficient_scope"
        challenge.token68.shouldBeNull()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", ",,, ,", "=", "==x", "\"", "\"unterminated", "realm=\"x\"", "(", "\u0000\u007f", "Bearer realm=\"\\"])
    fun `garbage never throws`(header: String) {
        shouldNotThrowAny { AuthChallenge.parse(header) }
    }

    // Found by AuthChallengePropertyTest: a token68 may start with `/`, which is no token character, so the parser
    // skipped it and read the rest as an auth parameter (`+7wiff=`).
    @Test
    fun `token68 starting with a slash`() {
        AuthChallenge.parse("Negotiate /+7WIfF=, Bearer realm=\"r\"").shouldContainExactly(
            AuthChallenge("negotiate", emptyMap(), "/+7WIfF="),
            bearer("realm" to "r"),
        )
    }

    @Test
    fun `parameters before any scheme are dropped`() {
        AuthChallenge.parse("realm=\"x\", Basic realm=\"y\"").shouldContainExactly(bearerOrBasic("basic", "realm" to "y"))
    }

    companion object {
        private fun bearerOrBasic(scheme: String, vararg parameters: Pair<String, String>) = AuthChallenge(scheme, linkedMapOf(*parameters))

        private fun bearer(vararg parameters: Pair<String, String>) = bearerOrBasic("bearer", *parameters)

        private fun basic(vararg parameters: Pair<String, String>) = bearerOrBasic("basic", *parameters)

        private fun case(header: String, vararg expected: AuthChallenge) = Arguments.of(header, expected.toList())

        @JvmStatic
        fun headers(): List<Arguments> = listOf(
            // Docker Hub
            case(
                "Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\"",
                bearer("realm" to "https://auth.docker.io/token", "service" to "registry.docker.io"),
            ),
            case(
                "Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\",scope=\"repository:library/ubuntu:pull\"",
                bearer(
                    "realm" to "https://auth.docker.io/token",
                    "service" to "registry.docker.io",
                    "scope" to "repository:library/ubuntu:pull",
                ),
            ),
            case(
                "Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\"," +
                    "scope=\"repository:samalba/my-app:pull,push\",error=\"insufficient_scope\"",
                bearer(
                    "realm" to "https://auth.docker.io/token",
                    "service" to "registry.docker.io",
                    "scope" to "repository:samalba/my-app:pull,push",
                    "error" to "insufficient_scope",
                ),
            ),
            // GHCR
            case(
                "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\",scope=\"repository:user/image:pull\"",
                bearer("realm" to "https://ghcr.io/token", "service" to "ghcr.io", "scope" to "repository:user/image:pull"),
            ),
            // ECR (Basic with a realm URL and a service)
            case(
                "Basic realm=\"https://123456789012.dkr.ecr.eu-central-1.amazonaws.com/\",service=\"ecr.amazonaws.com\"",
                basic("realm" to "https://123456789012.dkr.ecr.eu-central-1.amazonaws.com/", "service" to "ecr.amazonaws.com"),
            ),
            // GCR and Artifact Registry
            case(
                "Bearer realm=\"https://gcr.io/v2/token\",service=\"gcr.io\",scope=\"repository:project/image:pull\"",
                bearer("realm" to "https://gcr.io/v2/token", "service" to "gcr.io", "scope" to "repository:project/image:pull"),
            ),
            case(
                "Bearer realm=\"https://europe-docker.pkg.dev/v2/token\",service=\"europe-docker.pkg.dev\"",
                bearer("realm" to "https://europe-docker.pkg.dev/v2/token", "service" to "europe-docker.pkg.dev"),
            ),
            // Quay
            case(
                "Bearer realm=\"https://quay.io/v2/auth\",service=\"quay.io\"",
                bearer("realm" to "https://quay.io/v2/auth", "service" to "quay.io"),
            ),
            // Harbor 2.x and Harbor 1.x behind its Basic realm
            case(
                "Bearer realm=\"https://harbor.example.com/service/token\",service=\"harbor-registry\"",
                bearer("realm" to "https://harbor.example.com/service/token", "service" to "harbor-registry"),
            ),
            case("Basic realm=\"harbor\"", basic("realm" to "harbor")),
            // ACR
            case(
                "Bearer realm=\"https://myregistry.azurecr.io/oauth2/token\",service=\"myregistry.azurecr.io\"",
                bearer("realm" to "https://myregistry.azurecr.io/oauth2/token", "service" to "myregistry.azurecr.io"),
            ),
            // distribution registry with htpasswd
            case("Basic realm=\"Registry Realm\"", basic("realm" to "Registry Realm")),
            // several challenges in one header
            case(
                "Basic realm=\"basic\", Bearer realm=\"https://auth/token\",service=\"svc\"",
                basic("realm" to "basic"),
                bearer("realm" to "https://auth/token", "service" to "svc"),
            ),
            case(
                "Bearer realm=\"https://auth/token\", service=\"svc\", Basic realm=\"basic\"",
                bearer("realm" to "https://auth/token", "service" to "svc"),
                basic("realm" to "basic"),
            ),
            // case of scheme and parameter names is ignored, values keep theirs
            case("BEARER Realm=\"https://Auth/Token\",SERVICE=\"Svc\"", bearer("realm" to "https://Auth/Token", "service" to "Svc")),
            // whitespace around '=' and ','
            case("Bearer realm = \"r\" ,  service = \"s\"", bearer("realm" to "r", "service" to "s")),
            // escapes in quoted strings
            case(
                "Bearer realm=\"https://auth/\\\"quoted\\\"\",service=\"back\\\\slash\"",
                bearer("realm" to "https://auth/\"quoted\"", "service" to "back\\slash"),
            ),
            // quoted values may contain ',' and spaces
            case(
                "Bearer realm=\"r\",scope=\"repository:a:pull repository:b:pull,push\"",
                bearer("realm" to "r", "scope" to "repository:a:pull repository:b:pull,push"),
            ),
            // empty values
            case("Bearer realm=\"\",service=\"\"", bearer("realm" to "", "service" to "")),
            case("Bearer realm=,service=s", bearer("realm" to "", "service" to "s")),
            // unquoted values containing '=', '/' and ':'
            case(
                "Bearer realm=https://auth.example.com/token?a=b,service=registry:5000",
                bearer("realm" to "https://auth.example.com/token?a=b", "service" to "registry:5000"),
            ),
            // the first occurrence of a parameter wins
            case("Bearer realm=\"first\", realm=\"second\"", bearer("realm" to "first")),
            // unterminated quoted string takes the rest
            case("Bearer realm=\"https://auth/token", bearer("realm" to "https://auth/token")),
            // a scheme without parameters
            case("Bearer", AuthChallenge("bearer")),
            // token68
            case("Negotiate abc==", AuthChallenge("negotiate", emptyMap(), "abc==")),
            case("Negotiate YII+/a.b~c_d-e", AuthChallenge("negotiate", emptyMap(), "YII+/a.b~c_d-e")),
            case(
                "Negotiate abc==, Basic realm=\"x\"",
                AuthChallenge("negotiate", emptyMap(), "abc=="),
                basic("realm" to "x"),
            ),
            // a bare scheme after a comma is the next challenge, not a token68
            case("Negotiate, Basic", AuthChallenge("negotiate"), AuthChallenge("basic")),
            case("Negotiate, NTLM", AuthChallenge("negotiate"), AuthChallenge("ntlm")),
            case("Negotiate,Basic realm=\"x\"", AuthChallenge("negotiate"), basic("realm" to "x")),
            // a token after the scheme followed by '=' and a value is a parameter, not a token68
            case("Basic realm=abc", basic("realm" to "abc")),
            // empty input
            case(""),
            case("  ,  "),
        )
    }
}

class ScopeTest {
    @Test
    fun `prints actions sorted`() {
        Scope.repository("library/ubuntu", "push", "pull").toString() shouldBe "repository:library/ubuntu:pull,push"
        Scope.pull("a").toString() shouldBe "repository:a:pull"
        Scope.push("a").toString() shouldBe "repository:a:pull,push"
        Scope.CATALOG.toString() shouldBe "registry:catalog:*"
    }

    @Test
    fun `parses space separated scopes, names may contain colons`() {
        val scopes = "repository:a/b:pull  repository:host:5000/c:pull,push registry:catalog:* broken :x:y repository::pull"
        Scope.parseAll(scopes).shouldContainExactly(
            Scope.pull("a/b"),
            Scope.push("host:5000/c"),
            Scope.CATALOG,
            Scope.pull(""),
        )
    }

    @Test
    fun `merges scopes of the same resource and sorts them`() {
        val merged = Scope.merge(listOf(Scope.pull("b"), Scope.repository("b", "push"), Scope.pull("a"), Scope.CATALOG))

        merged.map { it.toString() }.shouldContainExactly("registry:catalog:*", "repository:a:pull", "repository:b:pull,push")
    }
}
