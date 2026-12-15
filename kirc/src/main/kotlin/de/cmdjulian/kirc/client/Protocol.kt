package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.HttpResponse
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.net.URLEncoder

/** Small helpers for the HTTP details of the distribution API. */
internal object Protocol {
    /**
     * The target of the `rel="next"` link of `Link` header [values] (RFC 5988/8288), as written (possibly relative),
     * or `null` if there is none.
     */
    fun nextLink(values: List<String>): String? {
        for (value in values) {
            var i = 0
            while (i < value.length) {
                val open = value.indexOf('<', i)
                val close = if (open < 0) -1 else value.indexOf('>', open)
                if (close < 0) break
                val end = endOfLink(value, close + 1)
                if (isNext(value.substring(close + 1, end))) return value.substring(open + 1, close).trim()
                i = end + 1
            }
        }
        return null
    }

    /** The index of the `, ` ending the link whose parameters start at [from] in [value] (quoted commas do not count). */
    private fun endOfLink(value: String, from: Int): Int {
        var quoted = false
        for (j in from until value.length) {
            when {
                value[j] == '"' -> quoted = !quoted
                value[j] == ',' && !quoted -> return j
            }
        }
        return value.length
    }

    private fun isNext(parameters: String): Boolean = parameters.split(';').any { parameter ->
        val name = parameter.substringBefore('=').trim()
        val relations = parameter.substringAfter('=', "").trim().trim('"')
        name.equals("rel", ignoreCase = true) && relations.split(' ').any { it.equals("next", ignoreCase = true) }
    }

    /**
     * Resolves a `Location` or `Link` target [value] against the URI of the request it answered, by RFC 3986 rules:
     * unlike [URI.resolve] (RFC 2396), a reference of only a query keeps the whole path of [base].
     *
     * @throws NetworkException if [value] is not a valid http(s) URI reference
     */
    fun resolve(base: URI, value: String): URI {
        val resolved = try {
            val reference = URI(value.trim())
            if (isQueryOnly(reference)) {
                val fragment = reference.rawFragment?.let { "#$it" }.orEmpty()
                URI("${base.scheme}://${base.rawAuthority}${base.rawPath.orEmpty()}?${reference.rawQuery}$fragment")
            } else {
                base.resolve(reference)
            }
        } catch (e: URISyntaxException) {
            throw NetworkException("invalid location from ${base.host}: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw NetworkException("invalid location from ${base.host}: ${e.message}", e)
        }
        if (resolved.scheme?.lowercase() !in setOf("http", "https") || resolved.host == null) {
            throw NetworkException("unsupported location from ${base.host}: ${resolved.scheme}")
        }
        return resolved
    }

    /** Whether [reference] is only a query (and maybe a fragment): no scheme, no authority, an empty path. */
    private fun isQueryOnly(reference: URI): Boolean =
        reference.scheme == null && reference.rawAuthority == null && reference.rawPath.isNullOrEmpty() && reference.rawQuery != null

    /** [uri] with `name=value` appended to its query, keeping all existing parameters. */
    fun withQueryParameter(uri: URI, name: String, value: String): URI {
        val parameter = encode(name) + "=" + encode(value)
        val query = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { "$it&$parameter" } ?: parameter
        return URI("${uri.scheme}://${uri.rawAuthority}${uri.rawPath ?: ""}?$query")
    }

    /** The decoded value of the first query parameter [name] of [uri], `null` if absent. */
    fun queryParameter(uri: URI, name: String): String? = uri.rawQuery.orEmpty().split('&')
        .firstOrNull { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) == name }
        ?.let { URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8) }

    /**
     * A query string (with leading `?`) of the [parameters] (name to value, in iteration order) whose value is not
     * `null`, empty if there are none.
     */
    fun query(parameters: Map<String, Any?>): String = parameters.entries.filter { it.value != null }
        .joinToString("&") { (name, value) -> encode(name) + "=" + encode(value.toString()) }
        .let { if (it.isEmpty()) "" else "?$it" }

    /** Reads the body of [response], at most [limit] bytes; a larger body throws what [tooLarge] returns. */
    fun readLimited(response: HttpResponse, limit: Int, tooLarge: (size: String) -> KircException): ByteArray {
        val length = response.headers["Content-Length"]?.toLongOrNull()
        if (length != null && length > limit) throw tooLarge(length.toString())
        val bytes = response.body.readNBytes(limit + 1)
        if (bytes.size > limit) throw tooLarge("more than $limit")
        return bytes
    }

    fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    /**
     * The upload offset a `Range: 0-<end>` header of an upload response confirms: `end + 1`, saturated at
     * [Long.MAX_VALUE]. `0-0` is ambiguous (distribution sends it for empty uploads too), it means 0 unless [atLeast]
     * says the registry has at least one byte. Returns `null` if the header is missing or malformed.
     */
    fun uploadOffset(range: String?, atLeast: Long): Long? {
        val value = range?.trim()?.removePrefix("bytes=") ?: return null
        val separator = value.indexOf('-')
        if (separator <= 0) return null
        val end = value.substring(separator + 1).toLongOrNull() ?: return null
        if (end < 0) return 0
        if (end == 0L && atLeast <= 0) return 0
        // saturates instead of overflowing to a negative offset; callers reject an offset beyond the blob
        return if (end == Long.MAX_VALUE) Long.MAX_VALUE else end + 1
    }

    /** The media type of a `Content-Type` header without parameters, `null` if absent or empty. */
    fun mediaType(contentType: String?): String? = contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * The referrers tag of [subject] for registries without referrers API: `<alg>-<ref>`, the algorithm truncated to
     * 32 and the hex to 64 characters, as the distribution spec defines it (e.g. `sha256-<hex>`).
     */
    fun referrersTag(subject: Digest): Tag = Tag("${subject.algorithm.value.take(32)}-${subject.hex.take(64)}")
}
