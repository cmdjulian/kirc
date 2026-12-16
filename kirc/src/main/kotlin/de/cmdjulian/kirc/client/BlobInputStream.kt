package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RequestTimeoutException
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.transport.HttpResponse
import java.io.EOFException
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The body of a blob from `start` (inclusive) to `end` (exclusive, `null` for the end of the blob). If reading fails
 * with a [NetworkException] or [RequestTimeoutException], the blob is requested again from the current position with a
 * `Range` header, at most [maxResumes] times, so a broken connection does not restart a large download. A registry
 * ignoring `Range` (200) is handled by skipping what was already read. A partial response (206) is read to the end of
 * its `Content-Range`: a body ending before it is a [NetworkException], and a range shorter than requested (RFC 9110
 * allows that) is continued with a request for the rest. A position at the size of the blob is its end: nothing is
 * requested once a `Content-Range` gave that size, and [open] returns `null` for it otherwise.
 *
 * @param open sends the `GET` for the given offset (with a `Range` header if it is not 0, or if [end] is set) and
 *   returns the 2xx response, or `null` if the blob ends at that offset (a 416 giving it as the size of the blob);
 *   throws for anything else
 */
internal class BlobInputStream(
    private val description: String,
    start: Long,
    private val end: Long?,
    private val maxResumes: Int,
    private val open: (offset: Long) -> HttpResponse?,
) : InputStream() {
    private val lock = ReentrantLock()
    private var position = start
    private var response: HttpResponse? = null

    /** The `Content-Range` of [response] if it is a 206, `null` for a 200. */
    private var range: ContentRange? = null
    private var resumes = 0

    /** The size of the blob once known from a `Content-Range`, `null` before. */
    private var size: Long? = null

    @Volatile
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
        lock.withLock {
            if (closed) throw NetworkException("$description: stream closed")
            response?.let { return it.body }
        }
        val opened = open(position) ?: run {
            // nothing left after position: the blob ends here
            size = position
            return InputStream.nullInputStream()
        }
        val openedRange = try {
            if (opened.status == 206) {
                ContentRange.parse(opened.headers["Content-Range"])?.takeIf { it.first == position }
                    ?: throw NetworkException("$description: unexpected Content-Range ${opened.headers["Content-Range"]}")
            } else {
                if (position > 0) {
                    try {
                        opened.body.skipNBytes(position)
                    } catch (e: EOFException) {
                        throw NetworkException("$description: body ended before offset $position", e)
                    }
                }
                null
            }
        } catch (e: Throwable) {
            opened.close()
            throw e
        }
        lock.withLock {
            if (closed) {
                opened.close()
                throw NetworkException("$description: stream closed")
            }
            response = opened
            range = openedRange
            openedRange?.total?.let { size = it }
            return opened.body
        }
    }

    /**
     * Whether the end of the current response at [position] is not the end of the stream: its partial range ended
     * before what was requested, so the rest is requested next. Throws if the body ended before its `Content-Range`.
     */
    private fun continues(): Boolean {
        val current = range ?: return false
        if (position < current.end) {
            throw NetworkException("$description: response ended at byte $position before the end ${current.end} of its Content-Range")
        }
        // the requested end, but never beyond the size of the blob
        val target = listOfNotNull(end, current.total).minOrNull() ?: return false
        return position < target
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
            // never beyond the size of the blob: a resume there would be answered with 416
            val remaining = listOfNotNull(end, size).minOrNull()?.let { it - position }
            if (remaining != null && remaining <= 0) return -1
            val toRead = if (remaining != null) minOf(len.toLong(), remaining).toInt() else len
            val read = try {
                val read = current().read(b, off, toRead)
                if (read < 0 && continues()) {
                    lock.withLock { response.also { response = null } }?.close()
                    continue
                }
                read
            } catch (e: KircException) {
                if (!canResume(e)) throw e
                resumes++
                lock.withLock { response.also { response = null } }?.close()
                continue
            }
            if (read > 0) position += read
            return read
        }
    }

    /** Whether the read that failed with [e] is retried with a new request from the current position. */
    private fun canResume(e: KircException): Boolean =
        !closed && (e is NetworkException || e is RequestTimeoutException) && resumes < maxResumes && !Thread.currentThread().isInterrupted

    override fun close() {
        val toClose = lock.withLock {
            if (closed) return
            closed = true
            response.also { response = null }
        }
        toClose?.close()
    }
}

/**
 * The size of the blob from the `Content-Range` [value] of a 416, which RFC 9110 writes as `bytes *` and `/<size>`, or
 * `null` if [value] is none.
 */
internal fun unsatisfiedRangeSize(value: String?): Long? =
    value?.trim()?.let(UNSATISFIED_RANGE::matchEntire)?.groupValues?.get(1)?.toLongOrNull()

private val UNSATISFIED_RANGE = Regex("bytes\\s+\\*/(\\d+)", RegexOption.IGNORE_CASE)

/** A `Content-Range: bytes first-last/total` of a 206: [first] and [end] (exclusive), [total] `null` if unknown (`*`). */
private class ContentRange(val first: Long, val end: Long, val total: Long?) {
    companion object {
        private val PATTERN = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)", RegexOption.IGNORE_CASE)

        fun parse(value: String?): ContentRange? {
            val match = value?.trim()?.let(PATTERN::matchEntire) ?: return null
            val first = match.groupValues[1].toLongOrNull() ?: return null
            val last = match.groupValues[2].toLongOrNull()?.takeIf { it >= first && it < Long.MAX_VALUE } ?: return null
            val total = match.groupValues[3].takeIf { it != "*" }?.let { it.toLongOrNull() ?: return null }
            return ContentRange(first, last + 1, total)
        }
    }
}

/**
 * The blob stream [RegistryClient.blob] returns: [input] verifies the blob when its end is read, and closing before
 * the end aborts the download instead of reading (and verifying) the rest like [DigestingInputStream.close] does.
 * Reads go through [top] (a stream over [input], e.g. one reporting progress); [verified] is called once, after the
 * read that verified the blob.
 */
internal class AbortingInputStream(
    private val input: DigestingInputStream,
    top: InputStream = input,
    private val verified: (() -> Unit)? = null,
) : FilterInputStream(top),
    CacheOrigin {
    private var reported = false

    override val fromCache: Boolean get() = input.fromCache

    override fun read(): Int = super.read().also { checkVerified() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { checkVerified() }

    override fun skip(n: Long): Long = super.skip(n).also { checkVerified() }

    private fun checkVerified() {
        if (reported || verified == null || !input.isComplete) return
        reported = true
        verified.invoke()
    }

    override fun close() {
        if (input.isComplete) input.close() else input.abort()
    }

    override fun markSupported(): Boolean = false
}
