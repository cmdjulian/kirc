package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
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
import de.cmdjulian.kirc.model.ErrorDetail
import de.cmdjulian.kirc.model.ErrorResponse
import de.cmdjulian.kirc.model.Registry
import io.github.oshai.kotlinlogging.KLogger
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.UnresolvedAddressException
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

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
 * Thread-safe. Closing it fails running calls with `IllegalStateException`, whether they wait for response headers,
 * pause before a retry or read a response body (their exchanges are aborted, the callers' threads are not interrupted),
 * and stops the watchdog; the transport belongs to the caller and stays open.
 */
internal class HttpExecutor(private val transport: HttpTransport, val settings: HttpSettings = HttpSettings()) : AutoCloseable {
    private val watchdog = listOfNotNull(settings.idleTimeout, settings.responseTimeout).minOrNull()
        ?.let { Watchdog(Watchdog.periodFor(it)) }
    private val running = ConcurrentHashMap.newKeySet<RunningCall>()
    private val closed = AtomicBoolean()

    /** Counted down by [close], so retry pauses end at once. */
    private val closing = CountDownLatch(1)

    /** Response bodies handed out and not closed yet; [close] aborts them. */
    private val openBodies: MutableSet<ResponseBodyStream> = ConcurrentHashMap.newKeySet()

    /**
     * Executes [request], following redirects (at most [HttpSettings.maxRedirects], `Authorization` is dropped when
     * the scheme, host or port changes), retrying transient failures and, with [auth], authenticating against the
     * registry and retrying once after a 401. Returns the final response whatever its status; the caller closes it.
     *
     * With [retryPostSend] `false` (for requests the registry may have committed before failing, like `DELETE`), an
     * idempotent request is not repeated after an I/O error once it was sent, nor after a 502, 503 or 504; a 429 is
     * still retried, since the registry did not process the request.
     *
     * @throws NetworkException if the connection failed after all attempts
     * @throws IOException if the request body's source cannot be opened or read (e.g. a deleted file); such a failure
     *   is the caller's, so it is thrown as is and never retried
     * @throws RequestTimeoutException if connecting timed out after all attempts, or the response headers did not
     *   arrive within [HttpSettings.responseTimeout]
     * @throws UnexpectedStatusException if there were too many redirects
     */
    fun execute(request: HttpRequest, auth: AuthContext? = null, retryPostSend: Boolean = true): HttpResponse {
        check(!closed.get()) { "client is closed" }
        val original = request.withHeaders(request.headers.with("User-Agent", settings.userAgent))
        val origin = Origin.of(original.uri)
        var hop = original
        var scopes = auth?.scopes.orEmpty()
        var authRetried = false
        var redirects = 0
        while (true) {
            val sameOrigin = Origin.of(hop.uri) == origin
            val toSend = when {
                !sameOrigin -> hop.withHeaders(hop.headers.without("Authorization"))
                auth != null -> auth.authorizer.authorize(hop, auth.registry, scopes)
                else -> hop
            }
            val response = executeWithRetries(toSend, retryPostSend)

            if (auth != null && shouldHandleUnauthorized(response.status, sameOrigin, authRetried)) {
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
     *
     * @param redact keep only error codes (OCI codes or the OAuth2 `error` code), never the messages or the raw body:
     *   for services that may echo the submitted secrets, like a token service
     */
    fun errorOf(request: HttpRequest, response: HttpResponse, redact: Boolean = false): RegistryException {
        val body = response.use {
            try {
                it.body.readNBytes(settings.errorBodyLimit)
            } catch (_: KircException) {
                ByteArray(0)
            } catch (_: IOException) {
                ByteArray(0)
            }
        }
        val parsed = ErrorResponse.parseOrNull(body)?.errors.orEmpty()
        val errors = if (redact) parsed.map { ErrorDetail(it.code) } else parsed
        val status = response.status
        val message = buildString {
            append(request).append(": ").append(status)
            // the registry's text is untrusted: strip control characters (terminal escapes, forged log lines) and cap it
            if (errors.isNotEmpty()) {
                append(": ").append(
                    errorSummary(errors.joinToString("; ") { err -> err.code.value + err.message?.let { ": $it" }.orEmpty() }),
                )
            } else if (redact) {
                oauthErrorCode(body)?.let { append(": ").append(it) }
            } else if (body.isNotEmpty()) {
                append(": ").append(errorSummary(body.decodeToString()))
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

    private fun errorSummary(text: String): String {
        val clean = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        return if (clean.length > ERROR_SUMMARY_LIMIT) clean.take(ERROR_SUMMARY_LIMIT).trimEnd() + "…" else clean
    }

    private fun shouldHandleUnauthorized(status: Int, sameOrigin: Boolean, authRetried: Boolean): Boolean =
        status == 401 && sameOrigin && !authRetried

    private fun executeWithRetries(request: HttpRequest, retryPostSend: Boolean): HttpResponse {
        var attempt = 1
        while (true) {
            val started = System.nanoTime()
            val sourceFailure = AtomicReference<IOException>()
            val response = try {
                watched(request, send(request, sourceFailure))
            } catch (e: IOException) {
                log(request, attempt, started) { "failed: ${e.javaClass.simpleName}: ${e.message}" }
                // the transport reports a failing body source like a network failure; it is the caller's, not retryable
                sourceFailure.get()?.let { throw it }
                if (attempt >= settings.maxAttempts || !isRetryable(request, e, retryPostSend)) throw networkError(request, e)
                pause(backoff(attempt++))
                continue
            }
            log(request, attempt, started) { "${response.status}" }
            if (attempt < settings.maxAttempts && isRetryable(request, response.status, retryPostSend)) {
                val delay = retryAfter(response.headers) ?: backoff(attempt)
                if (delay <= settings.maxRetryAfter) {
                    discard(response)
                    pause(delay)
                    attempt++
                    continue
                }
            }
            return response
        }
    }

    /**
     * Sends [request], aborting it if the response headers do not arrive within [HttpSettings.responseTimeout].
     *
     * The exchange runs on a virtual thread of its own and the caller waits for it: the watchdog and [close] interrupt
     * only that thread, never the caller's, so the caller's interrupt flag carries nothing but the caller's own cancel
     * and neither a timeout nor closing can swallow it or leave a stray interrupt behind. Interrupting the caller aborts
     * the exchange; a response that still arrives is closed. The caller waits on a latch, not a `Future`
     * (`CompletableFuture.get` can drop an interrupt that races the completion): a cancel either throws
     * `InterruptedException` here or, when it races the completion, stays set on the caller's thread.
     *
     * @throws IllegalStateException if the client is closed before or while the exchange runs
     */
    private fun send(original: HttpRequest, sourceFailure: AtomicReference<IOException>): HttpResponse {
        check(!closed.get()) { "client is closed" }
        val request = HttpRequest(original.method, original.uri, original.headers, sourced(original.body, sourceFailure))
        val timeout = settings.responseTimeout?.takeIf { watchdog != null }
        val outcome = AtomicReference<Result<HttpResponse>>()
        val done = CountDownLatch(1)
        val pending = PendingExchange(timeout?.saturatedNanos() ?: Long.MAX_VALUE) { exchange ->
            val body = if (timeout != null) tracked(request.body, exchange) else request.body
            outcome.set(runCatching { transport.execute(HttpRequest(request.method, request.uri, request.headers, body)) })
            done.countDown()
        }
        val call = RunningCall(pending, done)
        running.add(call)
        try {
            // a close() that iterated before the call was added must still be seen
            check(!closed.get()) { "client is closed" }
            if (timeout != null) watchdog?.register(pending)
            pending.start()
            try {
                done.await()
            } catch (e: InterruptedException) {
                abandon(pending, outcome)
                throw e
            } finally {
                if (timeout != null) watchdog?.unregister(pending)
            }
            if (call.aborted) {
                abandon(pending, outcome)
                throw IllegalStateException("client is closed", outcome.get()?.exceptionOrNull())
            }
            val timedOut = pending.finish()
            val response = outcome.get().getOrElse { cause ->
                if (timedOut && timeout != null) throw responseTimeout(request, timeout, cause.takeUnless { it is InterruptedException })
                throw cause
            }
            if (timedOut && timeout != null) {
                response.close()
                throw responseTimeout(request, timeout, null)
            }
            return response
        } finally {
            running.remove(call)
        }
    }

    /** Aborts the exchange of [pending]; nobody reads what it still returns, so a late response is closed. */
    private fun abandon(pending: PendingExchange, outcome: AtomicReference<Result<HttpResponse>>) {
        pending.worker.interrupt()
        Thread.ofVirtual().name("kirc-exchange").start {
            pending.worker.join()
            outcome.get()?.onSuccess(HttpResponse::close)
        }
    }

    /** A running [send]: [abort] interrupts its exchange's worker (never the caller) and wakes the waiting caller. */
    private class RunningCall(private val pending: PendingExchange, private val done: CountDownLatch) {
        @Volatile
        var aborted = false
            private set

        fun abort() {
            aborted = true
            pending.worker.interrupt()
            done.countDown()
        }
    }

    /**
     * Waits [delay] before a retry, or less if the executor is closed meanwhile.
     *
     * @throws IllegalStateException if the executor is closed
     * @throws InterruptedException if the calling thread is interrupted
     */
    private fun pause(delay: Duration) {
        check(!closing.await(delay.toNanos(), TimeUnit.NANOSECONDS)) { "client is closed" }
    }

    /** Reads [delegate], recording the first source [IOException] (but an interrupt) in [failure]. */
    private class SourceInputStream(delegate: InputStream, private val failure: AtomicReference<IOException>) :
        FilterInputStream(delegate) {
        override fun read(): Int = recorded(failure) { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = recorded(failure) { super.read(b, off, len) }

        override fun skip(n: Long): Long = recorded(failure) { super.skip(n) }

        override fun available(): Int = recorded(failure) { super.available() }
    }

    private fun responseTimeout(request: HttpRequest, timeout: Duration, cause: Throwable?) =
        RequestTimeoutException("$request: no response within ${timeout.toMillis()} ms", cause)

    /**
     * [body] recording the first [IOException] its source throws when opened or read in [failure], to tell it apart
     * from a transport failure. A file becomes a stream for that. Interrupts are not recorded: they are cancels.
     */
    private fun sourced(body: RequestBody, failure: AtomicReference<IOException>): RequestBody = when (body) {
        is RequestBody.Empty, is RequestBody.Bytes -> body

        is RequestBody.File -> RequestBody.Stream(
            body.length,
            { SourceInputStream(recorded(failure) { Files.newInputStream(body.path) }, failure) },
            body.contentType,
        )

        is RequestBody.Stream -> RequestBody.Stream(
            body.length,
            { SourceInputStream(recorded(failure) { body.opener.open() }, failure) },
            body.contentType,
        )
    }

    /** [body] reporting its read progress to [pending]; small in-memory bodies are sent at once and need no tracking. */
    private fun tracked(body: RequestBody, pending: PendingExchange): RequestBody = when (body) {
        is RequestBody.Empty -> body

        is RequestBody.Bytes -> if (body.bytes.size <= BYTES_TRACKING_THRESHOLD) {
            body
        } else {
            RequestBody.Stream(
                body.bytes.size.toLong(),
                { ProgressInputStream(ByteArrayInputStream(body.bytes), pending::touch) },
                body.contentType,
            )
        }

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

    private fun isRetryable(request: HttpRequest, e: IOException, retryPostSend: Boolean): Boolean = when (e) {
        is SSLException -> false

        // Nothing was sent, so even non-idempotent requests can be repeated.
        is ConnectException, is HttpConnectTimeoutException -> true

        else -> retryPostSend && request.isIdempotent()
    }

    /** A 429 means the registry did not process the request, so it is retried even without [retryPostSend]. */
    private fun isRetryable(request: HttpRequest, status: Int, retryPostSend: Boolean): Boolean =
        status in RETRY_STATUS && request.isIdempotent() && (retryPostSend || status == 429)

    private fun HttpRequest.isIdempotent() = method in IDEMPOTENT

    private fun backoff(attempt: Int): Duration {
        val base = settings.initialBackoff.multipliedBy(1L shl (attempt - 1).coerceAtMost(20))
            .coerceAtMost(settings.maxBackoff)
        val half = base.toMillis() / 2
        return Duration.ofMillis(half + ThreadLocalRandom.current().nextLong(half + 1))
    }

    private fun networkError(request: HttpRequest, e: IOException): KircException = when (e) {
        is HttpTimeoutException -> RequestTimeoutException("$request: ${e.message}", e)
        else -> NetworkException("$request failed: ${describeNetworkFailure(request.uri, e)}", e)
    }

    private fun redirectOf(request: HttpRequest, response: HttpResponse, original: HttpRequest): HttpRequest? {
        if (response.status !in REDIRECT_STATUS) return null
        val location = response.headers["Location"] ?: return null
        val target = try {
            // RFC 3986, like Link and Location headers: a query-only location keeps the whole path
            request.uri.resolveReference(location)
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

    /**
     * [response] with its body tracked: it times out when idle and [close] aborts it. A response arriving after [close]
     * is closed at once.
     *
     * @throws IllegalStateException if the executor is closed
     */
    private fun watched(request: HttpRequest, response: HttpResponse): HttpResponse {
        val body = try {
            ResponseBodyStream(response.body, request.toString(), watchdog, settings.idleTimeout, openBodies::remove)
        } catch (e: RuntimeException) {
            response.close()
            throw e
        }
        openBodies.add(body)
        // close() may have run between the add and here; it either aborted the body already or we do it now
        if (closed.get()) {
            body.abort()
            error("client is closed")
        }
        return HttpResponse(response.status, response.headers, body)
    }

    private inline fun log(request: HttpRequest, attempt: Int, started: Long, crossinline outcome: () -> String) {
        LOGGER.debug {
            val millis = (System.nanoTime() - started) / 1_000_000
            val retry = if (attempt > 1) " (attempt $attempt)" else ""
            "$request -> ${outcome()} in $millis ms$retry"
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closing.countDown()
        running.forEach(RunningCall::abort)
        openBodies.forEach(ResponseBodyStream::abort)
        watchdog?.close()
    }

    /** The scheme, host and port of a URI; `Authorization` is only sent to the origin it was meant for. */
    internal data class Origin(val scheme: String, val host: String, val port: Int) {
        override fun toString(): String = "$scheme://$host:$port"

        companion object {
            /** @throws IllegalArgumentException if [uri] has no scheme or no server-based host */
            fun of(uri: URI): Origin {
                val host = requireNotNull(uri.host) { "URI has no server-based host: ${uri.redacted()}" }
                val scheme = requireNotNull(uri.scheme) { "URI has no scheme: ${uri.redacted()}" }.lowercase()
                val port = if (uri.port >= 0) {
                    uri.port
                } else if (scheme == "https") {
                    443
                } else {
                    80
                }
                return Origin(scheme, host.lowercase(), port)
            }
        }
    }

    internal companion object {
        private val OAUTH_ERROR_CODE = Regex("[A-Za-z0-9_.-]{1,64}")

        /** The OAuth2 `error` code of an error [body] (RFC 6749 section 5.2), if it has a plain one. */
        private fun oauthErrorCode(body: ByteArray): String? {
            val json = try {
                Json.parseToJsonElement(body.decodeToString()) as? JsonObject
            } catch (_: SerializationException) {
                null
            }
            val error = json?.get("error") as? JsonPrimitive
            return error?.takeIf { it.isString }?.content?.takeIf(OAUTH_ERROR_CODE::matches)
        }

        // a SocketTimeoutException is an InterruptedIOException but no cancel: it is the source's own failure
        private inline fun <T> recorded(failure: AtomicReference<IOException>, block: () -> T): T = try {
            block()
        } catch (e: ClosedByInterruptException) {
            throw e
        } catch (e: SocketTimeoutException) {
            record(failure, e)
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: IOException) {
            record(failure, e)
        }

        private fun record(failure: AtomicReference<IOException>, e: IOException): Nothing {
            if (!Thread.currentThread().isInterrupted) failure.compareAndSet(null, e)
            throw e
        }

        private val LOGGER: KLogger = kircLogger("de.cmdjulian.kirc.http")
        private val IDEMPOTENT = setOf("GET", "HEAD", "PUT", "DELETE", "OPTIONS", "TRACE")
        private val RETRY_STATUS = setOf(429, 502, 503, 504)
        private val REDIRECT_STATUS = setOf(301, 302, 303, 307, 308)
        private const val DISCARD_LIMIT = 64 * 1024
        private const val BYTES_TRACKING_THRESHOLD = 64 * 1024
        private const val ERROR_SUMMARY_LIMIT = 200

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

/**
 * A readable reason for a failed request: the JDK client reports an unknown host or a refused connection as a
 * `ConnectException` without a message, the actual reason sits in its causes.
 */
internal fun describeNetworkFailure(uri: URI, e: IOException): String {
    val chain = generateSequence<Throwable>(e) { it.cause }.take(16).toList()
    val endpoint = if (uri.port == -1) uri.host else "${uri.host}:${uri.port}"
    val reason = chain.firstNotNullOfOrNull { it.message?.takeIf(String::isNotBlank) }
    return when {
        chain.any { it is UnresolvedAddressException || it is UnknownHostException } -> "unknown host ${uri.host}"
        chain.any { it is ConnectException } -> "cannot connect to $endpoint" + reason?.let { ": $it" }.orEmpty()
        else -> reason ?: e.javaClass.simpleName
    }
}
