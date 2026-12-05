package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.client.RegistryClientIntegrationTest
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.HttpTransport
import de.cmdjulian.kirc.transport.JdkHttpTransport
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.net.http.HttpRequest as JdkRequest
import java.net.http.HttpResponse as JdkResponse
import org.junit.jupiter.api.Tag as JUnitTag

/** [RegistryClient] with credentials from Docker configs against the basic and token registries of the integration matrix. */
@JUnitTag("integration")
@Timeout(120)
@DisabledOnOs(OS.WINDOWS)
class DockerConfigIntegrationTest {
    @TempDir
    lateinit var dir: Path

    private val closeables = ArrayList<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    @BeforeEach
    fun registriesRunning() = IntegrationRegistries.assumeAvailable()

    @AfterEach
    fun closeAll() = closeables.asReversed().forEach { it.close() }

    private val kirc = Credentials.Basic(IntegrationRegistries.USER, IntegrationRegistries.PASSWORD)

    private fun client(provider: CredentialProvider, transport: HttpTransport? = null): RegistryClient =
        RegistryClient.builder().credentials(provider).maxAttempts(2).apply { transport?.let(::transport) }.build().closeLater()

    /** Pushes an image with [client] and reads it back. */
    private fun pushAndPull(client: RegistryClient, target: Target) {
        val repository = target.repository("docker-config")
        val image = RegistryClientIntegrationTest.pushImage(client, repository, "v1")
        client.manifest(repository.withTag(Tag("v1"))).bytes() shouldBe image.bytes
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(names = ["REGISTRY2_BASIC", "ZOT_BASIC"])
    fun `config json auths with a legacy key against Basic registries`(target: Target) {
        val file = dir.resolve("config.json")
        DockerConfig.parse(
            """{"auths":{"http://${target.registry}/v2/":{"auth":"${Base64.getEncoder().encodeToString(
                "kirc:kirc-secret".encodeToByteArray(),
            )}"}}}""",
        ).write(file)

        pushAndPull(client(CredentialProvider.fromDockerConfig(file)), target)
        shouldThrow<UnauthorizedException> {
            client(CredentialProvider.anonymous()).tags(target.repository("docker-config"))
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(names = ["REGISTRY2_TOKEN", "ZOT_TOKEN"])
    fun `DOCKER_AUTH_CONFIG user and password are sent as Basic to the token service`(target: Target) {
        val env = DockerConfig.of(target.registry.value, kirc).toJson()
        val provider = DockerConfigCredentialProvider.builder()
            .environment(mapOf("DOCKER_AUTH_CONFIG" to env))
            .homeDirectory(dir)
            .build()
        val transport = RecordingTransport(JdkHttpTransport.create()).closeLater()

        pushAndPull(client(provider, transport), target)

        val realm = IntegrationRegistries.endpoint("realm")
        val tokenRequests = transport.requests.filter { it.uri.toString().startsWith(realm) }
        tokenRequests.shouldNotBeEmpty().forAll {
            it.method shouldBe "GET"
            it.headers["Authorization"] shouldBe "Basic " + Base64.getEncoder().encodeToString("kirc:kirc-secret".encodeToByteArray())
            it.uri.rawQuery shouldContain "account=kirc"
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(names = ["REGISTRY2_BASIC", "REGISTRY2_TOKEN", "ZOT_TOKEN"])
    fun `credentials from a credential helper`(target: Target) {
        val fake = FakeCredentialHelper(dir.resolve("bin"))
        val searchPath = fake.dir.toString()
        CredentialHelper.builder(fake.name).searchPath(searchPath).build().store(target.registry.value, kirc)
        val file = dir.resolve("config.json")
        DockerConfig.builder().credHelper(target.registry.value, fake.name).credsStore("not-installed").build().write(file)
        val provider = DockerConfigCredentialProvider.builder()
            .environment(mapOf("PATH" to searchPath, "DOCKER_CONFIG" to dir.toString()))
            .failOnHelperError(true)
            .build()

        pushAndPull(client(provider), target)
        fake.calls.filter { it.startsWith("get") }.shouldContainOnly("get ${target.registry.value}")
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(names = ["REGISTRY2_TOKEN", "ZOT_TOKEN"])
    fun `an identity token is exchanged with an OAuth2 refresh_token POST`(target: Target) {
        // docker_auth has no refresh tokens: an OAuth2 token service in front of it exchanges our refresh tokens for
        // docker_auth tokens of user kirc. The registry's challenge is pointed to it by the transport.
        val realm = IntegrationRegistries.endpoint("realm")
        val oauth = OAuthTokenService(realm, kirc).closeLater()
        val transport = RecordingTransport(JdkHttpTransport.create(), realm to oauth.realm).closeLater()
        val config = DockerConfig.of(target.registry.value, Credentials.IdentityToken("kirc", "kirc-refresh"))
        config.toJson() shouldContain "\"identitytoken\":\"kirc-refresh\""

        val client = client(DockerConfigCredentialProvider.builder().config(config).build(), transport)
        pushAndPull(client, target)
        // another repository needs another token: exchanged with the rotated refresh token
        RegistryClientIntegrationTest.pushImage(client, target.repository("docker-config-rotated"), "v1")

        oauth.forms.shouldNotBeEmpty().forAll {
            it["grant_type"] shouldBe "refresh_token"
            it["service"].shouldNotBeNull()
            it["client_id"] shouldBe "kirc"
        }
        oauth.forms shouldHaveAtLeastSize 2
        oauth.forms[0]["refresh_token"] shouldBe "kirc-refresh"
        // a rotated refresh token replaces the identity token
        oauth.forms[1]["refresh_token"] shouldBe "rotated-1"
        transport.requests.filter { it.uri.toString().startsWith(oauth.realm) }.map { it.method }.shouldContainOnly("POST")
        transport.requests.filter { it.uri.toString().startsWith(oauth.realm) }.forAll {
            it.headers["Authorization"].shouldBeNull()
        }
    }

    /** Records every request; optionally points auth challenges from one realm to another. */
    private class RecordingTransport(private val delegate: HttpTransport, private val realmReplacement: Pair<String, String>? = null) :
        HttpTransport {
        val requests: MutableList<HttpRequest> = CopyOnWriteArrayList()

        override fun execute(request: HttpRequest): HttpResponse {
            requests += request
            val response = delegate.execute(request)
            val [from, to] = realmReplacement ?: return response
            val challenges = response.headers.values("WWW-Authenticate")
            if (challenges.isEmpty()) return response
            val headers = response.headers.toBuilder().remove("WWW-Authenticate")
            challenges.forEach { headers.add("WWW-Authenticate", it.replace(from, to)) }
            return HttpResponse(response.status, headers.build(), response.body)
        }

        override fun close() = delegate.close()
    }

    /** An OAuth2 token service accepting `grant_type=refresh_token`, issuing docker_auth tokens of [user]. */
    private class OAuthTokenService(private val upstream: String, private val user: Credentials.Basic) : AutoCloseable {
        private val server = TestServer.http()
        private val http = HttpClient.newBuilder().executor { Thread.ofVirtual().start(it) }.build()
        private val validTokens = ConcurrentHashMap.newKeySet<String>().apply { add("kirc-refresh") }
        private val issued = AtomicInteger()
        val forms: MutableList<Map<String, String>> = CopyOnWriteArrayList()
        val realm: String = server.uri("/oauth/token").toString()

        init {
            server.handler = { exchange ->
                val form = exchange.requestBody.readAllBytes().decodeToString().split('&').filter { it.isNotEmpty() }.associate {
                    URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to
                        URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
                }
                forms += form
                if (exchange.requestMethod != "POST" || form["grant_type"] != "refresh_token" || form["refresh_token"] !in validTokens) {
                    exchange.json(400, """{"error":"invalid_grant"}""")
                } else {
                    val query = buildList {
                        form["service"]?.let { add("service=" + URLEncoder.encode(it, Charsets.UTF_8)) }
                        form["scope"]?.split(' ')?.filter { it.isNotEmpty() }?.forEach {
                            add("scope=" + URLEncoder.encode(it, Charsets.UTF_8))
                        }
                        add("account=" + user.username)
                    }.joinToString("&")
                    val basic = Base64.getEncoder().encodeToString("${user.username}:${user.password}".encodeToByteArray())
                    val response = http.send(
                        JdkRequest.newBuilder(URI("$upstream?$query")).header("Authorization", "Basic $basic").build(),
                        JdkResponse.BodyHandlers.ofString(),
                    )
                    check(response.statusCode() == 200) { "docker_auth answered ${response.statusCode()}" }
                    val token = (Json.parseToJsonElement(response.body()) as JsonObject)["token"] as JsonPrimitive
                    val rotated = "rotated-${issued.incrementAndGet()}"
                    validTokens += rotated
                    exchange.json(200, """{"access_token":"${token.content}","refresh_token":"$rotated","expires_in":300}""")
                }
            }
        }

        override fun close() {
            server.close()
            http.close()
        }
    }
}
