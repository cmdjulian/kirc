package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RequestTimeoutException
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.transport.HttpResponse
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
    private val lock = ReentrantLock()
    private var position = start
    private var response: HttpResponse? = null
    private var resumes = 0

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
        lock.withLock {
            if (closed) {
                opened.close()
                throw NetworkException("$description: stream closed")
            }
            response = opened
            return opened.body
        }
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
 * The blob stream [RegistryClient.blob] returns: [input] verifies the blob when its end is read, and closing before
 * the end aborts the download instead of reading (and verifying) the rest like [DigestingInputStream.close] does.
 */
internal class AbortingInputStream(private val input: DigestingInputStream) : FilterInputStream(input) {
    override fun close() {
        if (input.isComplete) input.close() else input.abort()
    }

    override fun markSupported(): Boolean = false
}
