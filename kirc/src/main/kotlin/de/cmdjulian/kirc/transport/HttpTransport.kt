package de.cmdjulian.kirc.transport

import java.io.IOException
import java.io.InputStream

/**
 * Executes single HTTP exchanges. kirc implements redirects, retries, authentication, timeouts on stalled bodies and
 * error mapping on top of it, so implementations stay small. [JdkHttpTransport] is the built-in implementation.
 *
 * Contract:
 * - never follow redirects and never retry; return every response, whatever its status
 * - stream request bodies and response bodies, never buffer them completely
 * - send HTTP/1.1 (registries and their CDNs behave best with it)
 * - interrupting the calling thread while it waits in [execute] or reads [HttpResponse.body] aborts the exchange
 *   and throws `InterruptedException` (not wrapped, also from `InputStream.read`)
 * - closing [HttpResponse] before its body is fully read aborts the exchange
 * - thread-safe; [close] releases all resources and aborts exchanges still running
 */
public interface HttpTransport : AutoCloseable {
    /**
     * Sends [request] and returns as soon as the response headers have arrived.
     *
     * @throws IOException if the exchange failed (connect, TLS, I/O); `java.net.http.HttpTimeoutException` for a
     *   connect timeout
     * @throws InterruptedException if the calling thread was interrupted; the exchange is aborted
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun execute(request: HttpRequest): HttpResponse

    /** Releases the transport. Exchanges still running are aborted. */
    override fun close()
}

/**
 * A response of an [HttpTransport]. It must be closed; closing it before [body] is read to the end aborts the
 * exchange instead of waiting for the rest of the body.
 *
 * @property status the HTTP status code
 * @property headers the response headers
 * @property body the streamed response body, empty for `HEAD` requests and bodiless responses
 */
public class HttpResponse(
    public val status: Int,
    public val headers: Headers,
    public val body: InputStream,
) : AutoCloseable {
    /** Closes [body], aborting the exchange if the body has not been read completely. */
    override fun close() {
        try {
            body.close()
        } catch (_: IOException) {
            // nothing left to release
        }
    }

    override fun toString(): String = "HttpResponse($status)"
}
