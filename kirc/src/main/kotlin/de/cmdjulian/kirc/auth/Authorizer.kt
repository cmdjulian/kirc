package de.cmdjulian.kirc.auth

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RegistryException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpExecutor
import de.cmdjulian.kirc.transport.HttpExecutor.Origin
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.RequestBody
import de.cmdjulian.kirc.transport.redacted
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException

/**
 * Authenticates requests to registries like the Docker daemon (`distribution/registry/client/auth`) and containerd's
 * docker resolver do:
 *
 * - the auth challenge of each registry origin is discovered once with `GET /v2/` and cached (only a 200 or 401
 *   answer is cached; after any other status the next request pings again)
 * - `Basic` challenges get the credentials directly
 * - `Bearer` challenges get a token from the challenge's realm: `GET` with `service`, repeated `scope` and `account`,
 *   with Basic authentication if a user name and password are known, anonymous otherwise; an identity token is
 *   exchanged with an OAuth2 `POST` (`grant_type=refresh_token`), falling back to `GET` if the realm does not support
 *   it (400, 401, 404 or 405, exactly like containerd: GCR answers 404, Artifactory 401, ACR 400). A `refresh_token`
 *   in the answer replaces the identity token for later exchanges with that realm until the registry or token
 *   service rejects a request. A 400 from the token service (e.g. `invalid_grant`) is an [UnauthorizedException], and
 *   so is a token (or a configured registry token) with a character other than visible ASCII, which no header could
 *   carry.
 * - tokens are cached per (registry, realm, service, scopes) and refreshed shortly before they expire; concurrent
 *   fetches of the same token are coalesced
 * - a 401 invalidates the token and credentials, merges the scope of the new challenge (`insufficient_scope`) and lets
 *   the request be retried once
 * - the token service rejecting the credentials (400, 401 or 403) drops them and the refresh tokens of the registry,
 *   asks the [CredentialProvider] again and fetches the token once more before the error is thrown
 *
 * Thread-safe and lock-free. Tokens and credentials never appear in exceptions or logs.
 *
 * @param http executes the challenge and token requests (without authentication)
 * @param oauthPasswordGrant also exchange user name and password with an OAuth2 `POST` (`grant_type=password`)
 *   instead of a `GET` with Basic authentication, like containerd; the Docker daemon does not
 */
internal class Authorizer(
    private val http: HttpExecutor,
    private val credentials: CredentialProvider,
    private val clientId: String = "kirc",
    private val oauthPasswordGrant: Boolean = false,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val challenges = ConcurrentHashMap<Origin, CompletableFuture<Ping>>()
    private val credentialCache = ConcurrentHashMap<Registry, Credentials>()
    private val tokens = ConcurrentHashMap<TokenKey, CompletableFuture<Token>>()
    private val refreshTokens = ConcurrentHashMap<RefreshKey, String>()

    /**
     * A token is fetched once per key. The [credentials] are part of it, so a retry with credentials provided again
     * never joins a fetch still running with the rejected ones.
     */
    private data class TokenKey(
        val registry: Registry,
        val realm: String,
        val service: String?,
        val scopes: List<String>,
        val credentials: Credentials,
    )

    private data class RefreshKey(val registry: Registry, val realm: String, val service: String?)

    private class Token(val value: String, val refreshAt: Instant, val refreshToken: String?)

    /** A field of a token request: a query parameter of the `GET`, or a form field of the OAuth2 `POST`; repeatable. */
    private data class FormField(val name: String, val value: String)

    /**
     * The auth challenges of the registry served at [endpoint]: pinged with `GET /v2/` on first use, then cached.
     * An empty list means no authentication is needed.
     *
     * @throws NetworkException if the registry cannot be reached; nothing is cached then
     */
    fun challenges(endpoint: URI): List<AuthChallenge> {
        val origin = Origin.of(endpoint)
        return coalesce(challenges, origin, valid = { true }, keep = { it.cacheable }) { ping(origin) }.challenges
    }

    /**
     * Returns [request] with the `Authorization` header for [registry] and [scopes], fetching a token if needed.
     * Requests outside the registry API (`/v2/`) are returned unchanged.
     */
    fun authorize(request: HttpRequest, registry: Registry, scopes: Set<Scope>): HttpRequest {
        val path = request.uri.rawPath.orEmpty()
        if (path != "/v2" && !path.startsWith("/v2/")) return request
        val credentials = credentialsFor(registry)
        if (credentials is Credentials.RegistryToken) {
            // never put the value into the message: it is a secret
            if (!isHeaderToken(credentials.token)) throw UnauthorizedException("registry token contains invalid characters")
            return request.withAuthorization("Bearer ${credentials.token}")
        }
        val challenge = select(challenges(request.uri)) ?: return request
        return when (challenge.scheme) {
            BEARER -> request.withAuthorization("Bearer ${tokenAskingAgain(registry, challenge, scopes, credentials)}")
            else -> if (credentials is Credentials.Basic) request.withAuthorization(basic(credentials)) else request
        }
    }

    /**
     * The token for [registry] and [scopes]; if the token service rejects [credentials], they and the refresh tokens
     * of [registry] are dropped and the token is fetched once more with the credentials provided again.
     */
    private fun tokenAskingAgain(registry: Registry, challenge: AuthChallenge, scopes: Set<Scope>, credentials: Credentials): String = try {
        token(registry, challenge, scopes, credentials)
    } catch (_: TokenRejected) {
        forget(registry)
        try {
            token(registry, challenge, scopes, credentialsFor(registry))
        } catch (again: TokenRejected) {
            throw again.error
        }
    }

    /** Drops the cached credentials and refresh tokens of [registry], so the next request asks for them again. */
    private fun forget(registry: Registry) {
        credentialCache.remove(registry)
        refreshTokens.keys.removeIf { it.registry == registry }
    }

    /**
     * Handles a 401 [response] to the authorized request [sent]: updates the cached challenge, invalidates the token
     * and credentials used, and returns the scopes to retry with (the challenge's scope merged in), or `null` if a
     * retry cannot succeed. Does not close [response].
     */
    fun unauthorized(sent: HttpRequest, response: HttpResponse, registry: Registry, scopes: Set<Scope>): Set<Scope>? {
        val fresh = AuthChallenge.parse(response.headers.values("WWW-Authenticate"))
        if (fresh.isNotEmpty()) challenges[Origin.of(sent.uri)] = CompletableFuture.completedFuture(Ping(fresh, true))
        forget(registry)
        val sentAuthorization = sent.headers["Authorization"]
        if (sentAuthorization != null && sentAuthorization.startsWith("Bearer ")) {
            val token = sentAuthorization.removePrefix("Bearer ")
            tokens.entries.removeIf { (_, future) -> future.isDone && !future.isCompletedExceptionally && future.join().value == token }
        }
        val challenge = select(fresh.ifEmpty { challenges(sent.uri) }) ?: return null
        return when (challenge.scheme) {
            BEARER -> Scope.merge(scopes + challenge.scope?.let(Scope::parseAll).orEmpty())
            else -> if (credentialsFor(registry) is Credentials.Basic) scopes else null
        }
    }

    /** The result of pinging `/v2/`; only a definite answer (200 or 401) is [cacheable]. */
    private class Ping(val challenges: List<AuthChallenge>, val cacheable: Boolean)

    private fun ping(origin: Origin): Ping {
        val uri = URI("${origin.scheme}://${hostForUri(origin.host)}:${origin.port}/v2/")
        val response = http.execute(HttpRequest("GET", uri))
        HttpExecutor.discard(response)
        return when (response.status) {
            401 -> Ping(AuthChallenge.parse(response.headers.values("WWW-Authenticate")), cacheable = true)
            in 200..299 -> Ping(emptyList(), cacheable = true)
            else -> Ping(emptyList(), cacheable = false)
        }
    }

    private fun credentialsFor(registry: Registry): Credentials {
        credentialCache[registry]?.let { return it }
        val found = credentials.credentials(registry)
        return credentialCache.putIfAbsent(registry, found) ?: found
    }

    /** A Bearer challenge with a realm wins over Basic, like containerd. */
    private fun select(challenges: List<AuthChallenge>): AuthChallenge? =
        challenges.firstOrNull { it.scheme == BEARER && !it.realm.isNullOrEmpty() }
            ?: challenges.firstOrNull { it.scheme == BASIC }

    private fun token(registry: Registry, challenge: AuthChallenge, scopes: Set<Scope>, credentials: Credentials): String {
        val realm = challenge.realm!!
        val sortedScopes = Scope.merge(scopes).map(Scope::toString)
        val key = TokenKey(registry, realm, challenge.service, sortedScopes, credentials)
        val token = coalesce(tokens, key, valid = { clock.instant() < it.refreshAt }, keep = { true }) {
            pruneExpired()
            val refreshKey = RefreshKey(registry, realm, challenge.service)
            val fetched = fetchToken(realmUri(realm), challenge.service, sortedScopes, credentials, refreshTokens[refreshKey])
            if (credentials is Credentials.IdentityToken && fetched.refreshToken != null) {
                refreshTokens[refreshKey] = fetched.refreshToken
            }
            fetched
        }
        return token.value
    }

    private fun pruneExpired() {
        val now = clock.instant()
        tokens.entries.removeIf { (_, future) ->
            future.isDone && (future.isCompletedExceptionally || now >= future.join().refreshAt)
        }
    }

    private fun realmUri(realm: String): URI {
        val uri = try {
            URI(realm)
        } catch (e: URISyntaxException) {
            throw UnauthorizedException("invalid token realm in auth challenge", cause = e)
        }
        if (!uri.isAbsolute || uri.scheme.lowercase() !in setOf("http", "https") || uri.host == null) {
            throw UnauthorizedException("invalid token realm in auth challenge: ${uri.redacted()}")
        }
        return uri
    }

    private fun fetchToken(realm: URI, service: String?, scopes: List<String>, credentials: Credentials, refreshToken: String?): Token =
        when (credentials) {
            is Credentials.IdentityToken -> oauthWithFallback(
                realm,
                service,
                scopes,
                form = listOf(FormField("grant_type", "refresh_token"), FormField("refresh_token", refreshToken ?: credentials.token)),
                fallbackAuthorization = basic(Credentials.Basic("", refreshToken ?: credentials.token)),
                account = null,
            )

            is Credentials.Basic -> if (oauthPasswordGrant) {
                oauthWithFallback(
                    realm,
                    service,
                    scopes,
                    form = listOf(
                        FormField("grant_type", "password"),
                        FormField("username", credentials.username),
                        FormField("password", credentials.password),
                    ),
                    fallbackAuthorization = basic(credentials),
                    account = credentials.username,
                )
            } else {
                getToken(realm, service, scopes, basic(credentials), credentials.username)
            }

            else -> getToken(realm, service, scopes, authorization = null, account = null)
        }

    private fun getToken(realm: URI, service: String?, scopes: List<String>, authorization: String?, account: String?): Token {
        val query = buildList {
            service?.let { add(FormField("service", it)) }
            scopes.forEach { add(FormField("scope", it)) }
            account?.takeIf { it.isNotEmpty() }?.let { add(FormField("account", it)) }
        }
        // the fields go into the query: appended after a fragment of the realm, they would never be sent
        val base = realm.toString().substringBefore('#')
        val uri = if (query.isEmpty()) URI(base) else URI(base + (if (realm.rawQuery == null) "?" else "&") + formEncode(query))
        val request = HttpRequest("GET", uri, authorization?.let { Headers.of("Authorization", it) } ?: Headers.EMPTY)
        val response = http.execute(request)
        if (response.status !in 200..299) throw tokenError(HttpRequest("GET", realm), response)
        return response.use { parseToken(realm, it) }
    }

    /** containerd's `FetchTokenWithOAuth`, falling back to [getToken] if the realm does not support OAuth2. */
    @Suppress("LongParameterList") // the token request's fields, as containerd passes them
    private fun oauthWithFallback(
        realm: URI,
        service: String?,
        scopes: List<String>,
        form: List<FormField>,
        fallbackAuthorization: String,
        account: String?,
    ): Token {
        val fields = buildList {
            addAll(form)
            if (service != null) add(FormField("service", service))
            add(FormField("client_id", clientId))
            if (scopes.isNotEmpty()) add(FormField("scope", scopes.joinToString(" ")))
        }
        val body = RequestBody.Bytes(formEncode(fields).encodeToByteArray(), "application/x-www-form-urlencoded; charset=utf-8")
        val response = http.execute(HttpRequest("POST", realm, Headers.EMPTY, body))
        if (response.status in OAUTH_FALLBACK_STATUS) {
            HttpExecutor.discard(response)
            return getToken(realm, service, scopes, fallbackAuthorization, account)
        }
        if (response.status !in 200..299) throw tokenError(HttpRequest("POST", realm), response)
        return response.use { parseToken(realm, it) }
    }

    /**
     * The token service rejecting a request with 400 (e.g. OAuth2 `invalid_grant`) means the credentials are bad; a
     * 400, 401 or 403 is thrown as [TokenRejected], so the credentials can be asked for again. The message carries
     * only the error codes, never the body.
     */
    private fun tokenError(request: HttpRequest, response: HttpResponse): RuntimeException {
        // the token service may echo the submitted secrets in its error body: keep only the error codes
        val error = http.errorOf(request, response, redact = true)
        return when (error.statusCode) {
            400 -> TokenRejected(UnauthorizedException(error.message, 400, error.errors))
            401, 403 -> TokenRejected(error)
            else -> error
        }
    }

    /** The token service rejected the credentials with [error]; never leaves the [Authorizer]. */
    private class TokenRejected(val error: RegistryException) : RuntimeException(error.message, error, false, false)

    private fun parseToken(realm: URI, response: HttpResponse): Token {
        val bytes = response.body.readNBytes(MAX_TOKEN_RESPONSE + 1)
        fun invalid(reason: String) = UnauthorizedException("invalid token response from ${realm.redacted()}: $reason")
        if (bytes.size > MAX_TOKEN_RESPONSE) throw invalid("larger than $MAX_TOKEN_RESPONSE bytes")
        val json = try {
            Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: throw invalid("not a JSON object")
        fun field(name: String) = (json[name] as? JsonPrimitive)?.takeIf { it.isString || it.contentOrNull != null }
        // access_token is the OAuth2 name and wins over the Docker name `token`, like Docker does.
        val value = field("access_token")?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: field("token")?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: throw invalid("no token")
        // The token service is untrusted; a value no header can carry would fail every request while cached.
        if (!isHeaderToken(value)) throw invalid("token contains characters not allowed in a header")
        val expiresIn = (field("expires_in")?.longOrNull ?: 0).coerceAtLeast(MIN_TOKEN_LIFETIME.seconds)
        val now = clock.instant()
        val issuedAt = field("issued_at")?.contentOrNull?.let {
            try {
                OffsetDateTime.parse(it).toInstant()
            } catch (_: DateTimeParseException) {
                null
            }
        }
        // Age by issued_at like Docker, unless the clocks are too far apart for it to make sense.
        val age = issuedAt?.let { Duration.between(it, now) }?.takeIf { !it.isNegative && it.seconds < expiresIn }
            ?: Duration.ZERO
        val remaining = Duration.ofSeconds(expiresIn).minus(age)
        val refreshToken = field("refresh_token")?.contentOrNull?.takeIf { it.isNotEmpty() }
        // Refresh when 90 % of the lifetime has passed, so a token never expires in flight.
        val lifetime = remaining.minus(remaining.dividedBy(10))
        // an expires_in beyond Instant.MAX saturates there instead of throwing a DateTimeException
        val refreshAt = if (lifetime >= Duration.between(now, Instant.MAX)) Instant.MAX else now.plus(lifetime)
        return Token(value, refreshAt, refreshToken)
    }

    /**
     * Returns the value cached under [key] if [valid], otherwise computes it once with [compute] while concurrent
     * callers for the same key wait for that result. Failures, and values not to [keep], are not cached beyond
     * handing them to those waiting. If the computing thread is interrupted, a waiting thread takes over.
     */
    private fun <K : Any, V> coalesce(
        cache: ConcurrentHashMap<K, CompletableFuture<V>>,
        key: K,
        valid: (V) -> Boolean,
        keep: (V) -> Boolean,
        compute: () -> V,
    ): V {
        while (true) {
            val existing = cache[key]
            if (existing != null) {
                @Suppress("SwallowedException")
                val value = try {
                    existing.get()
                } catch (e: ExecutionException) {
                    cache.remove(key, existing)
                    when (val cause = e.cause) {
                        is InterruptedException -> continue
                        is KircException -> throw cause
                        is RuntimeException -> throw cause
                        else -> throw NetworkException(cause?.message, cause)
                    }
                }
                if (valid(value)) return value
                cache.remove(key, existing)
                continue
            }
            val future = CompletableFuture<V>()
            if (cache.putIfAbsent(key, future) != null) continue
            try {
                val value = compute()
                future.complete(value)
                if (!keep(value)) cache.remove(key, future)
                return value
            } catch (e: Throwable) {
                cache.remove(key, future)
                future.completeExceptionally(e)
                throw e
            }
        }
    }

    private fun HttpRequest.withAuthorization(value: String) = withHeaders(headers.with("Authorization", value))

    private companion object {
        const val BEARER = "bearer"
        const val BASIC = "basic"
        const val MAX_TOKEN_RESPONSE = 1024 * 1024
        val MIN_TOKEN_LIFETIME: Duration = Duration.ofSeconds(60)
        val OAUTH_FALLBACK_STATUS = setOf(400, 401, 404, 405)

        fun basic(credentials: Credentials.Basic): String =
            "Basic " + Base64.getEncoder().encodeToString("${credentials.username}:${credentials.password}".encodeToByteArray())

        fun formEncode(fields: List<FormField>): String = fields.joinToString("&") { (name, value) ->
            URLEncoder.encode(name, Charsets.UTF_8) + "=" + URLEncoder.encode(value, Charsets.UTF_8)
        }

        /** Whether [token] can be sent in an `Authorization` header: non-empty, visible ASCII only (RFC 7235 token68 and more). */
        fun isHeaderToken(token: String): Boolean = token.isNotEmpty() && token.all { it in '\u0021'..'\u007e' }

        fun hostForUri(host: String): String = if (':' in host && !host.startsWith("[")) "[$host]" else host
    }
}
