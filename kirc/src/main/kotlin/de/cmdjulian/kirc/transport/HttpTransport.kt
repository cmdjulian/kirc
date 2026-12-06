package de.cmdjulian.kirc.transport

import java.io.IOException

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
 *
 * With a response timeout (`HttpSettings.responseTimeout`, on by default) kirc calls [execute] on a virtual thread of its
 * own while the calling thread waits, so the timeout can abort the exchange without touching the caller's interrupt
 * flag; thread locals of the calling thread are not visible in [execute] then. Response bodies are read on the calling
 * thread.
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
