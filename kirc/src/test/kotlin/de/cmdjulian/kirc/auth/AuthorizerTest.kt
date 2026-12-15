package de.cmdjulian.kirc.auth

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.AuthContext
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpExecutor
import de.cmdjulian.kirc.transport.HttpExecutorTest
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.JdkHttpTransport
import de.cmdjulian.kirc.transport.Recorded
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.URI
import java.net.URLDecoder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Protocol tests of the token authentication flow against a mock registry and token service. */
@Timeout(60)
class AuthorizerTest {
    private val server = TestServer.http()
    private val transport = JdkHttpTransport.create()
    private val http = HttpExecutor(transport, HttpExecutorTest.FAST.copy(maxAttempts = 1))
    private val clock = TestClock()
    private val registry = Registry(server.authority)

    @Volatile
    private var realm = server.uri("/token").toString()

    @AfterEach
    fun close() {
        http.close()
        transport.close()
        server.close()
    }

    private fun authorizer(credentials: Credentials = Credentials.Anonymous) =
        Authorizer(http, CredentialProvider.of(credentials), clock = clock)

    private fun Authorizer.get(path: String, vararg scopes: Scope): HttpResponse =
        http.execute(HttpRequest("GET", server.uri(path)), AuthContext(this, registry, scopes.toSet()))

    private fun Authorizer.status(path: String, vararg scopes: Scope): Int = get(path, *scopes).use { it.status }

    private fun bearer(scope: String? = null, error: String? = null) = buildString {
        append("Bearer realm=\"").append(realm).append("\",service=\"test-registry\"")
        scope?.let { append(",scope=\"").append(it).append('"') }
        error?.let { append(",error=\"").append(it).append('"') }
    }

    private fun basicHeader(user: String, password: String) =
        "Basic " + Base64.getEncoder().encodeToString("$user:$password".encodeToByteArray())

    /**
     * A registry using token authentication: tokens from `/token` are `tok-<n>` and grant the requested scopes; API
     * requests need a token whose scopes cover `repository:<name>:pull` (GET/HEAD) or `pull,push` (others).
     */
    private inner class TokenRegistry {
        val issued = ConcurrentHashMap<String, List<Scope>>()
        val tokenRequests = CopyOnWriteArrayList<Recorded>()
        val tokenForms = CopyOnWriteArrayList<Map<String, List<String>>>()
        val count = AtomicInteger()

        @Volatile
        var tokenResponse: (HttpExchange, Int, List<Scope>) -> Unit = { exchange, n, _ ->
            exchange.json(200, """{"token":"tok-$n"}""")
        }

        @Volatile
        var pingStatus: Int = 401

        init {
            server.handler = { exchange ->
                when (exchange.requestURI.path) {
                    "/token" -> token(exchange)

                    "/v2/" -> if (pingStatus ==
                        401
                    ) {
                        exchange.respond(401, "", "WWW-Authenticate" to bearer())
                    } else {
                        exchange.respond(pingStatus)
                    }

                    else -> api(exchange)
                }
            }
        }

        private fun token(exchange: HttpExchange) {
            tokenRequests += server.requests.last { it.path == "/token" }
            val form = if (exchange.requestMethod == "POST") parseForm(exchange.requestBody.readAllBytes().decodeToString()) else emptyMap()
            tokenForms += form
            val query = Recorded(exchange.requestMethod, exchange.requestURI, Headers.EMPTY, "").query
            val scopes = (query["scope"].orEmpty() + form["scope"].orEmpty()).flatMap { Scope.parseAll(it) }
            val n = count.incrementAndGet()
            issued["tok-$n"] = scopes
            tokenResponse(exchange, n, scopes)
        }

        private fun api(exchange: HttpExchange) {
            val name = exchange.requestURI.path.removePrefix("/v2/").substringBefore("/manifests/").substringBefore("/blobs/")
            val actions = if (exchange.requestMethod in setOf("GET", "HEAD")) setOf("pull") else setOf("pull", "push")
            val required = "repository:$name:${actions.sorted().joinToString(",")}"
            val granted = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.let(issued::get)
            when {
                granted == null -> exchange.respond(401, "", "WWW-Authenticate" to bearer(required))

                granted.none { it.type == "repository" && it.name == name && it.actions.containsAll(actions) } ->
                    exchange.respond(401, "", "WWW-Authenticate" to bearer(required, "insufficient_scope"))

                else -> exchange.respond(200, "ok")
            }
        }
    }

    @Test
    fun `Basic challenge gets the credentials directly`() {
        server.handler = { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") == basicHeader("user", "pass")) {
                exchange.respond(200)
            } else {
                exchange.respond(401, "", "WWW-Authenticate" to "Basic realm=\"Registry Realm\"")
            }
        }
        val authorizer = authorizer(Credentials.Basic("user", "pass"))

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200
        authorizer.status("/v2/b/manifests/latest", Scope.pull("b")) shouldBe 200

        server.requests.map { it.path }.shouldContainExactly("/v2/", "/v2/a/manifests/latest", "/v2/b/manifests/latest")
    }

    @Test
    fun `wrong Basic credentials are asked for again once, then the 401 is returned`() {
        server.handler = { it.respond(401, "", "WWW-Authenticate" to "Basic realm=\"r\"") }
        val asked = AtomicInteger()
        val authorizer = Authorizer(http, {
            asked.incrementAndGet()
            Credentials.Basic("user", "wrong")
        }, clock = clock)

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 401
        shouldThrow<UnauthorizedException> {
            http.send(HttpRequest("GET", server.uri("/v2/a/tags/list")), AuthContext(authorizer, registry, emptySet()))
        }.message shouldNotContain "wrong"

        server.requests.filter { it.path == "/v2/a/manifests/latest" } shouldHaveSize 2
        asked.get() shouldBeGreaterThanOrEqualTo 2
    }

    @Test
    fun `Bearer challenge fetches a token with service, scope and account using Basic auth`() {
        val mock = TokenRegistry()
        val authorizer = authorizer(Credentials.Basic("user", "pass"))

        authorizer.status("/v2/library/ubuntu/manifests/latest", Scope.pull("library/ubuntu")) shouldBe 200

        val tokenRequest = mock.tokenRequests.single()
        tokenRequest.method shouldBe "GET"
        tokenRequest.query shouldBe mapOf(
            "service" to listOf("test-registry"),
            "scope" to listOf("repository:library/ubuntu:pull"),
            "account" to listOf("user"),
        )
        tokenRequest.headers["Authorization"] shouldBe basicHeader("user", "pass")
        val apiRequest = server.requests.single { it.path == "/v2/library/ubuntu/manifests/latest" }
        apiRequest.headers["Authorization"] shouldBe "Bearer tok-1"
    }

    @Test
    fun `a realm with a fragment keeps service, scope and account in the query`() {
        val mock = TokenRegistry()
        realm = server.uri("/token").toString() + "#v2"

        authorizer(Credentials.Basic("user", "pass")).status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        mock.tokenRequests.single().query shouldBe mapOf(
            "service" to listOf("test-registry"),
            "scope" to listOf("repository:a:pull"),
            "account" to listOf("user"),
        )
    }

    @Test
    fun `several scopes are sent as repeated scope parameters, sorted and merged`() {
        val mock = TokenRegistry()
        val authorizer = authorizer()

        authorizer.status("/v2/b/blobs/uploads/", Scope.repository("b", "push"), Scope.pull("b"), Scope.pull("a"))

        mock.tokenRequests.first().query["scope"].shouldContainExactly("repository:a:pull", "repository:b:pull,push")
    }

    @Test
    fun `a challenge on the resource itself is answered and the request retried`() {
        val mock = TokenRegistry()
        mock.pingStatus = 200
        val authorizer = authorizer()

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        server.requests.map { it.path }.shouldContainExactly("/v2/", "/v2/a/manifests/latest", "/token", "/v2/a/manifests/latest")
        mock.tokenRequests.single().query["scope"].shouldContainExactly("repository:a:pull")
    }

    @Test
    fun `anonymous token requests have neither Authorization nor account`() {
        val mock = TokenRegistry()

        authorizer().status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        val tokenRequest = mock.tokenRequests.single()
        tokenRequest.headers["Authorization"].shouldBeNull()
        tokenRequest.query.keys.shouldContainExactlyInAnyOrder("service", "scope")
    }

    @Test
    fun `access_token wins over token`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, n, scopes ->
            mock.issued["access-$n"] = scopes
            exchange.json(200, """{"token":"tok-$n","access_token":"access-$n","expires_in":300}""")
        }

        authorizer().status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        server.requests.last().headers["Authorization"] shouldBe "Bearer access-1"
    }

    @Test
    fun `an empty access_token falls back to token, a response without token is rejected`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"tok-$n","access_token":""}""") }

        authorizer().status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        mock.tokenResponse = { exchange, _, _ -> exchange.json(200, """{"expires_in":300}""") }
        shouldThrow<UnauthorizedException> {
            authorizer().status("/v2/b/manifests/latest", Scope.pull("b"))
        }.message shouldContain "no token"
    }

    @Test
    fun `a token with characters not allowed in a header is rejected without leaking it and is not cached`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"secret-$n€","expires_in":600}""") }
        val authorizer = authorizer()

        for (bad in listOf("\\u20ac", "\\u0001", "\\n", " ")) {
            mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"secret-$n$bad","expires_in":600}""") }
            val error = shouldThrow<UnauthorizedException> { authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) }
            error.message shouldContain "token contains characters not allowed in a header"
            error.message shouldNotContain "secret-"
        }
        mock.count.get() shouldBe 4

        mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"tok-$n","expires_in":600}""") }
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200
    }

    @Test
    fun `a registry token with characters not allowed in a header is rejected without leaking it`() {
        TokenRegistry()

        for (bad in listOf("secret€", "secret\u0001", "secret\nX")) {
            val error = shouldThrow<UnauthorizedException> {
                authorizer(Credentials.RegistryToken(bad)).status("/v2/a/manifests/latest")
            }
            error.message shouldBe "registry token contains invalid characters"
        }
        server.requests.shouldBeEmpty()
    }

    @Test
    fun `tokens are cached per scope and reused until shortly before they expire`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"tok-$n","expires_in":600}""") }
        val authorizer = authorizer()

        repeat(3) { authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) }
        mock.count.get() shouldBe 1

        authorizer.status("/v2/b/manifests/latest", Scope.pull("b"))
        mock.count.get() shouldBe 2
        mock.tokenRequests.map { it.query["scope"] }.shouldContainExactly(listOf("repository:a:pull"), listOf("repository:b:pull"))

        clock.advance(Duration.ofSeconds(500)) // 90 % of 600 s not reached yet
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))
        mock.count.get() shouldBe 2

        clock.advance(Duration.ofSeconds(50)) // 550 s > 540 s: refreshed
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))
        mock.count.get() shouldBe 3
    }

    @Test
    fun `expires_in below 60 seconds is raised to 60`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"tok-$n","expires_in":5}""") }
        val authorizer = authorizer()

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))
        clock.advance(Duration.ofSeconds(30))
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))
        mock.count.get() shouldBe 1

        clock.advance(Duration.ofSeconds(25)) // 55 s > 90 % of 60 s
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))
        mock.count.get() shouldBe 2
    }

    // V06: the token service is untrusted; an expires_in beyond Instant.MAX must not escape as a DateTimeException
    @Test
    fun `a huge expires_in keeps the token practically forever`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"tok-$n","expires_in":${Long.MAX_VALUE}}""") }
        val authorizer = authorizer()

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200
        clock.advance(Duration.ofDays(365 * 1000L))
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        mock.count.get() shouldBe 1
    }

    @Test
    fun `issued_at ages the token`() {
        val mock = TokenRegistry()
        val issuedAt = clock.instant().minusSeconds(250).atOffset(ZoneOffset.UTC)
        mock.tokenResponse = { exchange, n, _ -> exchange.json(200, """{"token":"tok-$n","expires_in":300,"issued_at":"$issuedAt"}""") }
        val authorizer = authorizer()

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))
        clock.advance(Duration.ofSeconds(46)) // 50 s were left; refreshed after 45 s
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))

        mock.count.get() shouldBe 2
    }

    @Test
    fun `an identity token is exchanged with an OAuth2 POST`() {
        val mock = TokenRegistry()
        mock.tokenResponse =
            { exchange, n, _ -> exchange.json(200, """{"access_token":"tok-$n","refresh_token":"rotated-$n","expires_in":300}""") }
        val authorizer = authorizer(Credentials.IdentityToken("refresh-secret"))

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        val request = mock.tokenRequests.single()
        request.method shouldBe "POST"
        request.headers["Content-Type"] shouldStartWith "application/x-www-form-urlencoded"
        request.headers["Authorization"].shouldBeNull()
        mock.tokenForms.single() shouldBe mapOf(
            "grant_type" to listOf("refresh_token"),
            "refresh_token" to listOf("refresh-secret"),
            "service" to listOf("test-registry"),
            "client_id" to listOf("kirc"),
            "scope" to listOf("repository:a:pull"),
        )

        // a returned refresh_token replaces the identity token for the next exchange
        authorizer.status("/v2/b/manifests/latest", Scope.pull("b"))
        mock.tokenForms[1]["refresh_token"].shouldContainExactly("rotated-1")
    }

    @Test
    fun `the OAuth2 POST falls back to GET with the identity token as password on 404`() {
        val mock = TokenRegistry()
        val issue = mock.tokenResponse
        mock.tokenResponse = { exchange, n, scopes ->
            if (exchange.requestMethod == "POST") exchange.respond(404) else issue(exchange, n, scopes)
        }
        val authorizer = authorizer(Credentials.IdentityToken("refresh-secret"))

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        mock.tokenRequests.map { it.method }.shouldContainExactly("POST", "GET")
        val get = mock.tokenRequests[1]
        get.headers["Authorization"] shouldBe basicHeader("", "refresh-secret")
        get.query.keys.shouldContainExactlyInAnyOrder("service", "scope")
    }

    @Test
    fun `a token service rejecting the credentials with 400 is an UnauthorizedException without secrets`() {
        server.handler = { exchange ->
            when (exchange.requestURI.path) {
                "/v2/" -> exchange.respond(401, "", "WWW-Authenticate" to bearer())
                else -> exchange.json(400, """{"error":"invalid_grant","error_description":"refresh-secret is bad"}""")
            }
        }

        val error = shouldThrow<UnauthorizedException> {
            authorizer(Credentials.IdentityToken("refresh-secret")).get("/v2/a/manifests/latest", Scope.pull("a"))
        }

        error.statusCode shouldBe 400
        // only the OAuth2 error code, never the body that echoes the secret
        error.message shouldContain "invalid_grant"
        error.toString() shouldNotContain "refresh-secret"
        error.errors.toString() shouldNotContain "refresh-secret"

        // the rejected credentials are asked for again and the exchange is retried once
        server.requests.map { it.method + " " + it.path }
            .shouldContainExactly("GET /v2/", "POST /token", "GET /token", "POST /token", "GET /token")
    }

    @Test
    fun `credentials rejected by the token service are dropped and asked for again once`() {
        val mock = TokenRegistry()
        val issue = mock.tokenResponse
        mock.tokenResponse = { exchange, n, scopes ->
            if (exchange.requestHeaders.getFirst("Authorization") == basicHeader("user", "rotated")) {
                issue(exchange, n, scopes)
            } else {
                exchange.respond(401, """{"details":"incorrect username or password"}""")
            }
        }
        val passwords = ArrayDeque(listOf("old", "rotated"))
        val asked = AtomicInteger()
        val authorizer = Authorizer(http, {
            asked.incrementAndGet()
            Credentials.Basic("user", passwords.removeFirstOrNull() ?: "rotated")
        }, clock = clock)

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        asked.get() shouldBe 2
        mock.tokenRequests.map { it.headers["Authorization"] }.shouldContainExactly(
            basicHeader("user", "old"),
            basicHeader("user", "rotated"),
        )
    }

    @Test
    fun `credentials the token service keeps rejecting are asked for again only once, then the error is thrown`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, _, _ -> exchange.respond(403, "") }
        val asked = AtomicInteger()
        val authorizer = Authorizer(http, {
            asked.incrementAndGet()
            Credentials.Basic("user", "wrong")
        }, clock = clock)

        shouldThrow<DeniedException> { authorizer.get("/v2/a/manifests/latest", Scope.pull("a")) }.statusCode shouldBe 403

        asked.get() shouldBe 2
        mock.tokenRequests shouldHaveSize 2
        server.requests(path = "/v2/a/manifests/latest").shouldBeEmpty()
    }

    @Test
    fun `a retry with credentials provided again does not join a token fetch made with the rejected ones`() {
        // W56: B's token fetch is rejected; before B asks for the credentials again, A (which read the old credentials
        // before they were forgotten) starts a fetch with them. B's retry must send the new credentials, not wait for A.
        val pingHeld = CountDownLatch(1)
        val releasePing = CountDownLatch(1)
        val oldFetchHeld = CountDownLatch(1)
        val newFetchSent = CountDownLatch(1)
        val oldFetches = AtomicInteger()
        server.handler = { exchange ->
            when (exchange.requestURI.path) {
                "/v2/" -> {
                    if (exchange.requestHeaders.getFirst("Host").orEmpty().startsWith("localhost")) {
                        pingHeld.countDown()
                        releasePing.await(30, TimeUnit.SECONDS)
                    }
                    exchange.respond(401, "", "WWW-Authenticate" to bearer())
                }

                "/token" -> if (exchange.requestHeaders.getFirst("Authorization") == basicHeader("user", "new")) {
                    newFetchSent.countDown()
                    exchange.json(200, """{"token":"good"}""")
                } else {
                    if (oldFetches.incrementAndGet() == 2) {
                        oldFetchHeld.countDown()
                        // held until B sent its own fetch with the new credentials (or long enough for B to join it)
                        newFetchSent.await(5, TimeUnit.SECONDS)
                    }
                    exchange.respond(401, "")
                }

                else -> exchange.respond(404)
            }
        }
        val asked = AtomicInteger()
        val inProvider = CountDownLatch(1)
        val releaseProvider = CountDownLatch(1)
        val authorizer = Authorizer(http, {
            if (asked.incrementAndGet() == 1) {
                Credentials.Basic("user", "old")
            } else {
                inProvider.countDown()
                releaseProvider.await(30, TimeUnit.SECONDS)
                Credentials.Basic("user", "new")
            }
        }, clock = clock)
        val scopes = setOf(Scope.pull("a"))
        val pool = Executors.newCachedThreadPool()
        try {
            // A reads the old credentials, then waits for its ping on another origin of the same registry
            val a = pool.submit<HttpRequest> {
                authorizer.authorize(HttpRequest("GET", URI("http://localhost:${server.port}/v2/a/manifests/latest")), registry, scopes)
            }
            pingHeld.await(30, TimeUnit.SECONDS).shouldBeTrue()
            // B's fetch with the old credentials is rejected; B forgets them and asks the provider again
            val b =
                pool.submit<HttpRequest> {
                    authorizer.authorize(HttpRequest("GET", server.uri("/v2/a/manifests/latest")), registry, scopes)
                }
            inProvider.await(30, TimeUnit.SECONDS).shouldBeTrue()
            // now A starts its fetch with the old credentials it read before they were forgotten
            releasePing.countDown()
            oldFetchHeld.await(30, TimeUnit.SECONDS).shouldBeTrue()
            releaseProvider.countDown()

            b.get(30, TimeUnit.SECONDS).headers["Authorization"] shouldBe "Bearer good"
            a.get(30, TimeUnit.SECONDS).headers["Authorization"] shouldBe "Bearer good"
        } finally {
            releasePing.countDown()
            releaseProvider.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `a rotated refresh token rejected by the token service falls back to the configured identity token`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, n, _ ->
            val presented = mock.tokenForms.last()["refresh_token"]?.single()
                ?: exchange.requestHeaders.getFirst("Authorization")?.let { header ->
                    Base64.getDecoder().decode(header.removePrefix("Basic ")).decodeToString().substringAfter(':')
                }
            if (presented == "refresh-secret") {
                exchange.json(200, """{"access_token":"tok-$n","refresh_token":"rotated-$n","expires_in":300}""")
            } else {
                exchange.json(400, """{"error":"invalid_grant"}""")
            }
        }
        val authorizer = authorizer(Credentials.IdentityToken("refresh-secret"))

        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200
        clock.advance(Duration.ofSeconds(300))
        // rotated-1 was revoked: the POST and its GET fallback are rejected, the retry uses the identity token
        authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) shouldBe 200

        mock.tokenRequests.map { it.method }.shouldContainExactly("POST", "POST", "GET", "POST")
        mock.tokenForms.mapNotNull { it["refresh_token"]?.single() }.shouldContainExactly("refresh-secret", "rotated-1", "refresh-secret")
    }

    @Test
    fun `OCI error messages of the token service are not part of the exception`() {
        val mock = TokenRegistry()
        mock.tokenResponse = { exchange, _, _ ->
            exchange.json(401, """{"errors":[{"code":"UNAUTHORIZED","message":"password s3cr3t is wrong","detail":"s3cr3t"}]}""")
        }

        val error = shouldThrow<UnauthorizedException> {
            authorizer(Credentials.Basic("user", "s3cr3t")).get("/v2/a/manifests/latest", Scope.pull("a"))
        }

        error.statusCode shouldBe 401
        error.message shouldContain "UNAUTHORIZED"
        error.toString() shouldNotContain "s3cr3t"
        error.errors.toString() shouldNotContain "s3cr3t"
        mock.tokenRequests shouldHaveSize 2
    }

    @Test
    fun `credentials are never part of exception messages`() {
        server.handler = { exchange ->
            when (exchange.requestURI.path) {
                "/v2/" -> exchange.respond(401, "", "WWW-Authenticate" to bearer())
                else -> exchange.respond(403, "denied")
            }
        }

        val authorizer = authorizer(Credentials.Basic("user", "s3cr3t"))
        val error = HttpExecutorTest.catchThrowable {
            http.send(HttpRequest("GET", server.uri("/v2/a/manifests/latest")), AuthContext(authorizer, registry, setOf(Scope.pull("a"))))
        }

        error.toString() shouldNotContain "s3cr3t"
        error.toString() shouldNotContain Base64.getEncoder().encodeToString("user:s3cr3t".encodeToByteArray())
    }

    @Test
    fun `a 401 with a fresh token is retried exactly once, then UnauthorizedException`() {
        val mock = TokenRegistry()
        server.handler.let { routed ->
            server.handler = { exchange ->
                if (exchange.requestURI.path == "/v2/a/manifests/latest") {
                    exchange.respond(401, """{"errors":[{"code":"UNAUTHORIZED"}]}""", "WWW-Authenticate" to bearer("repository:a:pull"))
                } else {
                    routed(exchange)
                }
            }
        }
        val authorizer = authorizer(Credentials.Basic("user", "pass"))

        shouldThrow<UnauthorizedException> {
            http.send(HttpRequest("GET", server.uri("/v2/a/manifests/latest")), AuthContext(authorizer, registry, setOf(Scope.pull("a"))))
        }

        server.requests(path = "/v2/a/manifests/latest") shouldHaveSize 2
        // the rejected token was invalidated, so the retry used a new one
        mock.count.get() shouldBe 2
        server.requests(path = "/v2/a/manifests/latest").map { it.headers["Authorization"] }.shouldContainExactly(
            "Bearer tok-1",
            "Bearer tok-2",
        )
    }

    @Test
    fun `an insufficient_scope challenge merges its scope and retries`() {
        val mock = TokenRegistry()
        val authorizer = authorizer()

        // asks for pull only, but PUT needs pull,push
        val status =
            http.execute(
                HttpRequest("PUT", server.uri("/v2/a/manifests/latest")),
                AuthContext(authorizer, registry, setOf(Scope.pull("a"))),
            )
                .use { it.status }

        status shouldBe 200
        mock.tokenRequests.map { it.query["scope"] }.shouldContainExactly(listOf("repository:a:pull"), listOf("repository:a:pull,push"))
    }

    @Test
    fun `concurrent requests share one ping and one token fetch`() {
        val mock = TokenRegistry()
        val issue = mock.tokenResponse
        mock.tokenResponse = { exchange, n, scopes ->
            Thread.sleep(300)
            issue(exchange, n, scopes)
        }
        val authorizer = authorizer()

        Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            val results = List(16) { threads.submit<Int> { authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) } }
            results.map { it.get() }.shouldContainOnly(200)
        }

        server.requests(path = "/v2/") shouldHaveSize 1
        mock.count.get() shouldBe 1
    }

    @Test
    fun `a waiting thread takes over when the thread fetching the token is interrupted`() {
        val mock = TokenRegistry()
        val issue = mock.tokenResponse
        val firstArrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        mock.tokenResponse = { exchange, n, scopes ->
            if (n == 1) {
                firstArrived.countDown()
                release.await(20, TimeUnit.SECONDS)
            }
            issue(exchange, n, scopes)
        }
        val authorizer = authorizer()
        authorizer.challenges(server.base) // ping first, so both threads wait on the token only

        val first = AtomicReference<Throwable>()
        val fetching = Thread.ofVirtual().start {
            try {
                authorizer.status("/v2/a/manifests/latest", Scope.pull("a"))
            } catch (e: Throwable) {
                first.set(e)
            }
        }
        try {
            firstArrived.await(10, TimeUnit.SECONDS).shouldBeTrue()
            val second = Executors.newVirtualThreadPerTaskExecutor().use { threads ->
                val waiting = threads.submit<Int> { authorizer.status("/v2/a/manifests/latest", Scope.pull("a")) }
                Thread.sleep(200) // let it wait for the token being fetched
                fetching.interrupt()
                waiting.get(20, TimeUnit.SECONDS)
            }
            fetching.join(10_000)

            first.get().shouldBeInstanceOf<InterruptedException>()
            second shouldBe 200
            mock.count.get() shouldBe 2
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a ping answered with an error is not cached`() {
        val mock = TokenRegistry()
        mock.pingStatus = 503
        val authorizer = authorizer()

        authorizer.challenges(server.base).shouldBeEmpty()
        mock.pingStatus = 401
        authorizer.challenges(server.base).single().realm shouldBe realm
        authorizer.challenges(server.base).single().realm shouldBe realm

        server.requests(path = "/v2/") shouldHaveSize 2
    }

    @Test
    fun `a registry token is sent as is without ping or token fetch`() {
        server.handler = { it.respond(200) }

        authorizer(Credentials.RegistryToken("bearer-secret")).status("/v2/a/manifests/latest") shouldBe 200

        server.requests.single().headers["Authorization"] shouldBe "Bearer bearer-secret"
    }

    @Test
    fun `requests outside the registry API are not authorized`() {
        TokenRegistry()
        server.handler.let { routed ->
            server.handler = { exchange -> if (exchange.requestURI.path == "/blob") exchange.respond(200) else routed(exchange) }
        }

        authorizer(Credentials.Basic("u", "p")).status("/blob") shouldBe 200

        server.requests.single().headers["Authorization"].shouldBeNull()
    }

    @Test
    fun `credential providers are asked once per registry and chained`() {
        val asked = AtomicInteger()
        val first = CredentialProvider {
            asked.incrementAndGet()
            Credentials.Anonymous
        }
        val chain = CredentialProvider.chain(first, CredentialProvider.of(registry.value, Credentials.Basic("u", "p")))
        server.handler = { exchange ->
            if (exchange.requestHeaders.getFirst("Authorization") ==
                basicHeader("u", "p")
            ) {
                exchange.respond(200)
            } else {
                exchange.respond(401, "", "WWW-Authenticate" to "Basic realm=\"r\"")
            }
        }
        val authorizer = Authorizer(http, chain, clock = clock)

        repeat(3) { authorizer.status("/v2/a/tags/list") shouldBe 200 }

        asked.get() shouldBe 1
        CredentialProvider.chain(first).credentials(Registry("other.example")) shouldBe Credentials.Anonymous
    }

    private fun parseForm(body: String): Map<String, List<String>> = body.split('&').filter { it.isNotEmpty() }.groupBy(
        { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) },
        { URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8) },
    )

    private class TestClock : Clock() {
        @Volatile
        private var now: Instant = Instant.parse("2026-01-01T00:00:00Z")

        fun advance(duration: Duration) {
            now = now.plus(duration)
        }

        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }
}
