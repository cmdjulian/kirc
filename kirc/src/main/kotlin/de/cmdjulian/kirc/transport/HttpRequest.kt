package de.cmdjulian.kirc.transport

import java.net.URI
import java.net.URISyntaxException

/**
 * An HTTP request handed to an [HttpTransport].
 *
 * @property method the request method in upper case, e.g. `GET`
 * @property uri the absolute `http` or `https` URI
 * @property headers the request headers; `Content-Length`, `Host`, `Connection`, `Expect` and `Upgrade` are managed by
 *   the transport and ignored if present
 * @property body the request body
 */
public class HttpRequest @JvmOverloads constructor(
    public val method: String,
    public val uri: URI,
    public val headers: Headers = Headers.EMPTY,
    public val body: RequestBody = RequestBody.Empty,
) {
    init {
        require(method.isNotEmpty() && method.all { it in 'A'..'Z' }) { "invalid method: \"$method\"" }
        require(uri.isAbsolute && uri.scheme.lowercase() in setOf("http", "https") && uri.host != null) {
            "not an absolute http(s) URI: ${uri.redacted()}"
        }
    }

    /** Returns a copy with other headers. */
    public fun withHeaders(headers: Headers): HttpRequest = HttpRequest(method, uri, headers, body)

    /** Returns a copy with another URI. */
    public fun withUri(uri: URI): HttpRequest = HttpRequest(method, uri, headers, body)

    /** Method and URI without its query, which may hold signed upload state. Headers are never included. */
    override fun toString(): String = "$method ${uri.redacted()}"
}

/** The URI without user info, query and fragment, safe to log and to put into exception messages. */
internal fun URI.redacted(): String = buildString {
    append(scheme).append("://")
    if (host != null) {
        append(host)
        if (port >= 0) append(':').append(port)
    } else {
        // not parsed as server-based (e.g. `foo.123:5000`): the authority without user info
        append(rawAuthority?.substringAfterLast('@').orEmpty())
    }
    append(rawPath ?: "")
}

/**
 * Resolves the URI reference [value] (a `Location` or `Link` target, trimmed) against this URI by RFC 3986 rules:
 * unlike [URI.resolve] (RFC 2396), a reference of only a query keeps the whole path of this URI.
 *
 * @throws URISyntaxException if [value] is no URI reference
 * @throws IllegalArgumentException if [value] cannot be resolved against this URI
 */
internal fun URI.resolveReference(value: String): URI {
    val reference = URI(value.trim())
    return if (reference.isQueryOnly()) {
        val fragment = reference.rawFragment?.let { "#$it" }.orEmpty()
        URI("$scheme://$rawAuthority${rawPath.orEmpty()}?${reference.rawQuery}$fragment")
    } else {
        resolve(reference)
    }
}

/** Whether this reference is only a query (and maybe a fragment): no scheme, no authority, an empty path. */
private fun URI.isQueryOnly(): Boolean = scheme == null && rawAuthority == null && rawPath.isNullOrEmpty() && rawQuery != null
