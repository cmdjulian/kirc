package de.cmdjulian.kirc.transport

import java.io.IOException
import java.io.InputStream

/**
 * A response of an [HttpTransport]. It must be closed; closing it before [body] is read to the end aborts the
 * exchange instead of waiting for the rest of the body.
 *
 * @property status the HTTP status code
 * @property headers the response headers
 * @property body the streamed response body, empty for `HEAD` requests and bodiless responses
 */
public class HttpResponse(public val status: Int, public val headers: Headers, public val body: InputStream) : AutoCloseable {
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
