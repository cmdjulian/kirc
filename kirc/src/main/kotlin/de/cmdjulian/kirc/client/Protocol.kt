package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RequestTimeoutException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.transport.HttpResponse
import java.io.FilterInputStream
import java.io.InputStream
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
                if (open < 0) break
                val close = value.indexOf('>', open)
                if (close < 0) break
                var j = close + 1
                var quoted = false
                while (j < value.length) {
                    val c = value[j]
                    if (c == '"') {
                        quoted = !quoted
                    } else if (c == ',' && !quoted) {
                        break
                    }
                    j++
                }
                if (isNext(value.substring(close + 1, j))) return value.substring(open + 1, close).trim()
                i = j + 1
            }
        }
        return null
    }

    private fun isNext(parameters: String): Boolean = parameters.split(';').any { parameter ->
        val name = parameter.substringBefore('=').trim()
        val relations = parameter.substringAfter('=', "").trim().trim('"')
        name.equals("rel", ignoreCase = true) && relations.split(' ').any { it.equals("next", ignoreCase = true) }
    }

    /**
     * Resolves a `Location` or `Link` target [value] against the URI of the request it answered.
     *
     * @throws NetworkException if [value] is not a valid http(s) URI reference
     */
    fun resolve(base: URI, value: String): URI {
        val resolved = try {
            base.resolve(URI(value.trim()))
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
        .joinToString("&") { [name, value] -> encode(name) + "=" + encode(value.toString()) }
        .let { if (it.isEmpty()) "" else "?$it" }

    fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    /**
     * The upload offset a `Range: 0-<end>` header of an upload response confirms: `end + 1`. `0-0` is ambiguous
     * (distribution sends it for empty uploads too), it means 0 unless [atLeast] says the registry has at least one
     * byte. Returns `null` if the header is missing or malformed.
     */
    fun uploadOffset(range: String?, atLeast: Long): Long? {
        val value = range?.trim()?.removePrefix("bytes=") ?: return null
        val separator = value.indexOf('-')
        if (separator <= 0) return null
        val end = value.substring(separator + 1).toLongOrNull() ?: return null
        if (end < 0) return 0
        if (end == 0L && atLeast <= 0) return 0
        return end + 1
    }

    /** The media type of a `Content-Type` header without parameters, `null` if absent or empty. */
    fun mediaType(contentType: String?): String? = contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * The referrers tag of [subject] for registries without referrers API: `<alg>-<ref>`, the algorithm truncated to
     * 32 and the hex to 64 characters, as the distribution spec defines it (e.g. `sha256-<hex>`).
     */
    fun referrersTag(subject: Digest): String = "${subject.algorithm.value.take(32)}-${subject.hex.take(64)}"
}

/**
 * The body of a blob from `start` (inclusive) to `end` (exclusive, `null` for the end of the blob). If reading fails
 * with a [NetworkException] or [RequestTimeoutException], the blob is requested again from the current position with a
 * `Range` header, at most [maxResumes] times, so a broken connection does not restart a large download. A registry
 * ignoring `Range` (200) is handled by skipping what was already read.
 *
 * @param open sends the `GET` for the given offset (with a `Range` header if it is not 0, or if [end] is set) and
 *   returns the 2xx response, throwing for anything else
 */
internal class BlobInputStream(
    private val description: String,
    start: Long,
    private val end: Long?,
    private val maxResumes: Int,
    private val open: (offset: Long) -> HttpResponse,
) : InputStream() {
    private var position = start
    private var response: HttpResponse? = null
    private var resumes = 0
    private var closed = false

    /** The `Content-Length` of the first response, `null` if unknown. */
    var firstLength: Long? = null
        private set

    /** Sends the first request now, so errors such as 404 surface before the first read. */
    fun connect(): BlobInputStream = apply {
        current()
        firstLength = response?.headers?.get("Content-Length")?.toLongOrNull()
    }

    private fun current(): InputStream {
        response?.let { return it.body }
        val opened = open(position)
        try {
            if (opened.status == 206) {
                val start = opened.headers["Content-Range"]?.trim()?.removePrefix("bytes")?.trim()
                    ?.substringBefore('-')?.toLongOrNull()
                if (start != position) throw NetworkException("$description: unexpected Content-Range ${opened.headers["Content-Range"]}")
            } else if (position > 0) {
                opened.body.skipNBytes(position)
            }
        } catch (e: Throwable) {
            opened.close()
            throw e
        }
        response = opened
        return opened.body
    }

    override fun read(): Int {
        val one = ByteArray(1)
        while (true) {
            val read = read(one, 0, 1)
            if (read < 0) return -1
            if (read == 1) return one[0].toInt() and 0xff
        }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw NetworkException("$description: stream closed")
        if (len == 0) return 0
        while (true) {
            val remaining = end?.let { it - position }
            if (remaining != null && remaining <= 0) return -1
            val toRead = if (remaining != null) minOf(len.toLong(), remaining).toInt() else len
            val read = try {
                current().read(b, off, toRead)
            } catch (e: KircException) {
                if ((e !is NetworkException && e !is RequestTimeoutException) || resumes >= maxResumes) throw e
                if (Thread.currentThread().isInterrupted) throw e
                resumes++
                response?.close()
                response = null
                continue
            }
            if (read > 0) position += read
            return read
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        response?.close()
    }
}

/**
 * The blob stream [RegistryClient.blob] returns: [input] verifies the blob when its end is read, and closing before
 * the end aborts the download instead of reading (and verifying) the rest like [DigestingInputStream.close] does.
 */
internal class AbortingInputStream(private val input: DigestingInputStream) : FilterInputStream(input) {
    override fun close() {
        if (input.isComplete) input.close() else input.abort()
    }

    override fun markSupported(): Boolean = false
}

/** Counts the bytes read from [input]. */
internal class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    @Volatile
    var count: Long = 0
        private set

    override fun read(): Int = super.read().also { if (it >= 0) count++ }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }

    override fun skip(n: Long): Long = super.skip(n).also { count += it }

    override fun markSupported(): Boolean = false
}
