package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.KircVersion
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RateLimitedException
import de.cmdjulian.kirc.RegistryException
import de.cmdjulian.kirc.RequestTimeoutException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.auth.Authorizer
import de.cmdjulian.kirc.auth.Scope
import de.cmdjulian.kirc.kircLogger
import de.cmdjulian.kirc.model.ErrorResponse
import de.cmdjulian.kirc.model.Registry
import io.github.oshai.kotlinlogging.KLogger
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URISyntaxException
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.ThreadLocalRandom
import javax.net.ssl.SSLException

/**
 * Settings of [HttpExecutor].
 *
 * @property maxAttempts attempts per exchange including the first one; 1 disables retries
 * @property idleTimeout how long a response body read may block before the connection is closed; `null` disables it
 * @property responseTimeout how long to wait for the response headers after the last progress of the request body
 *   (or after sending a request without body); `null` disables it. Generous by default because registries may
 *   take a while to commit a large blob upload.
 * @property maxRetryAfter the longest `Retry-After` honored; a longer one is not waited for and the response returned
 * @property errorBodyLimit how many bytes of an error response body are read to build the exception
 */
internal data class HttpSettings(
    val userAgent: String = KircVersion.USER_AGENT,
    val maxAttempts: Int = 3,
    val maxRedirects: Int = 10,
    val idleTimeout: Duration? = Duration.ofSeconds(60),
    val responseTimeout: Duration? = Duration.ofMinutes(5),
    val initialBackoff: Duration = Duration.ofMillis(250),
    val maxBackoff: Duration = Duration.ofSeconds(8),
    val maxRetryAfter: Duration = Duration.ofSeconds(60),
    val errorBodyLimit: Int = 64 * 1024,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        require(maxRedirects >= 0) { "maxRedirects must not be negative" }
        require(idleTimeout == null || (!idleTimeout.isNegative && !idleTimeout.isZero)) { "invalid idle timeout" }
        require(responseTimeout == null || (!responseTimeout.isNegative && !responseTimeout.isZero)) {
            "invalid response timeout"
        }
    }
}

/**
 * Who to authenticate as for a request to a registry, see [HttpExecutor.execute].
 *
 * @property scopes the token scopes the request needs, e.g. `repository:library/ubuntu:pull`
 */
internal class AuthContext(val authorizer: Authorizer, val registry: Registry, val scopes: Set<Scope>)

/**
 * The HTTP plumbing above an [HttpTransport]: `User-Agent`, authentication, redirects, retries, timeouts for stalled
 * exchanges (waiting for headers, reading bodies), logging and mapping of error responses to [RegistryException]s.
 *
 * Thread-safe. Closing it stops the watchdog; the transport belongs to the caller.
 */
internal class HttpExecutor(private val transport: HttpTransport, val settings: HttpSettings = HttpSettings()) : AutoCloseable {
    private val watchdog = listOfNotNull(settings.idleTimeout, settings.responseTimeout).minOrNull()
        ?.let { Watchdog(Watchdog.periodFor(it)) }

    /**
     * Executes [request], following redirects (at most [HttpSettings.maxRedirects], `Authorization` is dropped when
     * the scheme, host or port changes), retrying transient failures and, with [auth], authenticating against the
     * registry and retrying once after a 401. Returns the final response whatever its status; the caller closes it.
     *
     * @throws NetworkException if the connection failed after all attempts
     * @throws RequestTimeoutException if connecting timed out after all attempts, or the response headers did not
     *   arrive within [HttpSettings.responseTimeout]
     * @throws UnexpectedStatusException if there were too many redirects
     */
    fun execute(request: HttpRequest, auth: AuthContext? = null): HttpResponse {
        val original = request.withHeaders(request.headers.with("User-Agent", settings.userAgent))
        val origin = Origin.of(original.uri)
        var hop = original
        var scopes = auth?.scopes ?: emptySet()
        var authRetried = false
        var redirects = 0
        while (true) {
            val sameOrigin = Origin.of(hop.uri) == origin
            val toSend = when {
                !sameOrigin -> hop.withHeaders(hop.headers.without("Authorization"))
                auth != null -> auth.authorizer.authorize(hop, auth.registry, scopes)
                else -> hop
            }
            val response = executeWithRetries(toSend)

            if (response.status == 401 && auth != null && sameOrigin && !authRetried) {
                val retryScopes = try {
                    auth.authorizer.unauthorized(toSend, response, auth.registry, scopes)
                } catch (e: Throwable) {
                    discard(response)
                    throw e
                }
                if (retryScopes != null) {
                    discard(response)
                    authRetried = true
                    scopes = retryScopes
                    continue
                }
            }

            val next = try {
                redirectOf(hop, response, original)
            } catch (e: Throwable) {
                discard(response)
                throw e
            } ?: return response
            discard(response)
            if (++redirects > settings.maxRedirects) {
                throw UnexpectedStatusException("$request: stopped after ${settings.maxRedirects} redirects", response.status)
            }
            hop = next
        }
    }

    /**
     * Like [execute], but throws the matching [RegistryException] for a response that is not 2xx.
     */
    fun send(request: HttpRequest, auth: AuthContext? = null): HttpResponse {
        val response = execute(request, auth)
        if (response.status !in 200..299) throw errorOf(request, response)
        return response
    }

    /**
     * Maps an error [response] to the matching [RegistryException], reading at most [HttpSettings.errorBodyLimit]
     * bytes of its body for the OCI error codes. Closes [response].
     */
    fun errorOf(request: HttpRequest, response: HttpResponse): RegistryException {
        val body = response.use {
            try {
                it.body.readNBytes(settings.errorBodyLimit)
            } catch (_: KircException) {
                ByteArray(0)
            } catch (_: IOException) {
                ByteArray(0)
            }
        }
        val errors = ErrorResponse.parseOrNull(body)?.errors.orEmpty()
        val status = response.status
        val message = buildString {
            append(request).append(": ").append(status)
            if (errors.isNotEmpty()) {
                append(": ").append(errors.joinToString("; ") { e -> e.code.value + (e.message?.let { ": $it" } ?: "") })
            } else if (body.isNotEmpty()) {
                append(": ").append(body.decodeToString().take(200).map { if (it.isISOControl()) ' ' else it }.joinToString("").trim())
            }
        }
        return when (status) {
            401 -> UnauthorizedException(message, status, errors)
            403 -> DeniedException(message, status, errors)
            404 -> NotFoundException(message, status, errors)
            429 -> RateLimitedException(message, status, errors, retryAfter(response.headers))
            else -> UnexpectedStatusException(message, status, errors)
        }
    }

    private fun executeWithRetries(request: HttpRequest): HttpResponse {
        var attempt = 1
        while (true) {
            val started = System.nanoTime()
            val response = try {
                watched(request, send(request))
            } catch (e: IOException) {
                log(request, attempt, started) { "failed: ${e.javaClass.simpleName}: ${e.message}" }
                if (attempt >= settings.maxAttempts || !isRetryable(request, e)) throw networkError(request, e)
                Thread.sleep(backoff(attempt++))
                continue
            }
            log(request, attempt, started) { "${response.status}" }
            if (attempt < settings.maxAttempts && response.status in RETRY_STATUS && request.isIdempotent()) {
                val delay = retryAfter(response.headers) ?: backoff(attempt)
                if (delay <= settings.maxRetryAfter) {
                    discard(response)
                    Thread.sleep(delay)
                    attempt++
                    continue
                }
            }
            return response
        }
    }

    /** Sends [request], aborting it if the response headers do not arrive within [HttpSettings.responseTimeout]. */
    private fun send(request: HttpRequest): HttpResponse {
        val timeout = settings.responseTimeout
        if (timeout == null || watchdog == null) return transport.execute(request)
        val pending = PendingExchange(Thread.currentThread(), timeout.toNanos())
        val tracked = HttpRequest(request.method, request.uri, request.headers, tracked(request.body, pending))
        fun timedOut(cause: Throwable?) = RequestTimeoutException(
            "$request: no response within ${timeout.toMillis()} ms",
            cause,
        )
        watchdog.register(pending)
        val response = try {
            transport.execute(tracked)
        } catch (e: Throwable) {
            watchdog.unregister(pending)
            if (pending.finish()) throw timedOut(e.takeUnless { it is InterruptedException })
            throw e
        }
        watchdog.unregister(pending)
        if (pending.finish()) {
            response.close()
            throw timedOut(null)
        }
        return response
    }

    /** [body] reporting its read progress to [pending]; in-memory bodies are sent at once and need no tracking. */
    private fun tracked(body: RequestBody, pending: PendingExchange): RequestBody = when (body) {
        is RequestBody.Empty, is RequestBody.Bytes -> body

        is RequestBody.File -> RequestBody.Stream(
            body.length,
            { ProgressInputStream(Files.newInputStream(body.path), pending::touch) },
            body.contentType,
        )

        is RequestBody.Stream -> RequestBody.Stream(
            body.length,
            { ProgressInputStream(body.opener.open(), pending::touch) },
            body.contentType,
        )
    }

    private fun isRetryable(request: HttpRequest, e: IOException): Boolean = when (e) {
        is SSLException -> false

        // Nothing was sent, so even non-idempotent requests can be repeated.
        is ConnectException, is HttpConnectTimeoutException -> true

        else -> request.isIdempotent()
    }

    private fun HttpRequest.isIdempotent() = method in IDEMPOTENT

    private fun backoff(attempt: Int): Duration {
        val base = settings.initialBackoff.multipliedBy(1L shl (attempt - 1).coerceAtMost(20))
            .coerceAtMost(settings.maxBackoff)
        val half = base.toMillis() / 2
        return Duration.ofMillis(half + ThreadLocalRandom.current().nextLong(half + 1))
    }

    private fun networkError(request: HttpRequest, e: IOException): KircException = when (e) {
        is HttpTimeoutException -> RequestTimeoutException("$request: ${e.message}", e)
        else -> NetworkException("$request failed: ${e.message ?: e.javaClass.simpleName}", e)
    }

    private fun redirectOf(request: HttpRequest, response: HttpResponse, original: HttpRequest): HttpRequest? {
        if (response.status !in REDIRECT_STATUS) return null
        val location = response.headers["Location"] ?: return null
        val target = try {
            request.uri.resolve(URI(location))
        } catch (e: URISyntaxException) {
            throw NetworkException("$request: invalid redirect location", e)
        } catch (e: IllegalArgumentException) {
            throw NetworkException("$request: invalid redirect location", e)
        }
        if (target.scheme?.lowercase() !in setOf("http", "https") || target.host == null) {
            throw NetworkException("$request: unsupported redirect location ${target.redacted()}")
        }
        // Like Go's http.Client: 303, and 301/302 for anything but GET/HEAD, continue as GET without a body.
        val toGet = (response.status == 303 && request.method != "HEAD") ||
            (response.status in 301..302 && request.method !in setOf("GET", "HEAD"))
        val headers = if (Origin.of(target) == Origin.of(original.uri)) original.headers else original.headers.without("Authorization")
        return if (toGet) {
            HttpRequest("GET", target, headers.without("Content-Type"), RequestBody.Empty)
        } else {
            HttpRequest(request.method, target, headers, request.body)
        }
    }

    private fun watched(request: HttpRequest, response: HttpResponse): HttpResponse = HttpResponse(
        response.status,
        response.headers,
        ResponseBodyStream(response.body, request.toString(), watchdog, settings.idleTimeout),
    )

    private inline fun log(request: HttpRequest, attempt: Int, started: Long, crossinline outcome: () -> String) {
        LOGGER.debug {
            val millis = (System.nanoTime() - started) / 1_000_000
            val retry = if (attempt > 1) " (attempt $attempt)" else ""
            "$request -> ${outcome()} in $millis ms$retry"
        }
    }

    override fun close() {
        watchdog?.close()
    }

    /** The scheme, host and port of a URI; `Authorization` is only sent to the origin it was meant for. */
    internal data class Origin(val scheme: String, val host: String, val port: Int) {
        override fun toString(): String = "$scheme://$host:$port"

        companion object {
            fun of(uri: URI): Origin {
                val scheme = uri.scheme.lowercase()
                val port = if (uri.port >= 0) {
                    uri.port
                } else if (scheme == "https") {
                    443
                } else {
                    80
                }
                return Origin(scheme, uri.host.lowercase(), port)
            }
        }
    }

    internal companion object {
        private val LOGGER: KLogger = kircLogger("de.cmdjulian.kirc.http")
        private val IDEMPOTENT = setOf("GET", "HEAD", "PUT", "DELETE", "OPTIONS", "TRACE")
        private val RETRY_STATUS = setOf(429, 502, 503, 504)
        private val REDIRECT_STATUS = setOf(301, 302, 303, 307, 308)
        private const val DISCARD_LIMIT = 64 * 1024

        /** Reads a little of the body so the connection can be reused, then closes it. */
        fun discard(response: HttpResponse) {
            try {
                response.body.readNBytes(DISCARD_LIMIT)
            } catch (_: IOException) {
                // closed below
            } catch (_: KircException) {
                // closed below
            } finally {
                response.close()
            }
        }

        /** The delay a `Retry-After` header (seconds or HTTP date) asks for, `null` if absent or malformed. */
        fun retryAfter(headers: Headers): Duration? {
            val value = headers["Retry-After"]?.trim() ?: return null
            value.toLongOrNull()?.let { return if (it >= 0) Duration.ofSeconds(it) else null }
            return try {
                val date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
                Duration.between(Instant.now(), date).coerceAtLeast(Duration.ZERO)
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }
}
