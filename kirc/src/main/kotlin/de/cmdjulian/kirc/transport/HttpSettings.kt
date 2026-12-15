package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.KircVersion
import java.time.Duration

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
        require(isHeaderValue(userAgent)) { "invalid user agent: not allowed in an HTTP header" }
        require(maxRedirects >= 0) { "maxRedirects must not be negative" }
        require(idleTimeout == null || (!idleTimeout.isNegative && !idleTimeout.isZero)) { "invalid idle timeout" }
        require(responseTimeout == null || (!responseTimeout.isNegative && !responseTimeout.isZero)) {
            "invalid response timeout"
        }
    }
}

/**
 * This duration in nanoseconds, [Long.MAX_VALUE] (practically forever) if it does not fit in a `long` (beyond about
 * 292 years, e.g. `ChronoUnit.FOREVER`), where [Duration.toNanos] would throw an `ArithmeticException`.
 */
internal fun Duration.saturatedNanos(): Long = if (this > MAX_NANOS) Long.MAX_VALUE else toNanos()

private val MAX_NANOS: Duration = Duration.ofNanos(Long.MAX_VALUE)
