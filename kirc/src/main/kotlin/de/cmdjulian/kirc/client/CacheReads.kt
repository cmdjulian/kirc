package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.DigestingInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The blob reads of a [RegistryClient] through its [BlobCache]: hits are verified like downloads (a mismatch is
 * [invalidated][BlobCache.invalidate]), downloads are teed into a [BlobCache.Writer] and committed once verified.
 * Nothing the cache throws fails a read.
 */
internal class CacheReads(private val cache: BlobCache) {
    /** The verifying stream of the cached content of [descriptor], `null` on a miss. */
    fun hit(descriptor: Descriptor): DigestingInputStream? {
        val cached = quietly { cache.open(descriptor) } ?: return null
        val stream = if (descriptor.size >= 0) {
            DigestingInputStream(cached, descriptor.digest, descriptor.size)
        } else {
            DigestingInputStream(cached, descriptor.digest)
        }
        stream.fromCache = true
        stream.onVerification { ok -> if (!ok) quietly { cache.invalidate(descriptor) } }
        return stream
    }

    /** The cached content of [descriptor] from [offset], at most [length] bytes (`null`: to its end); `null` on a miss. */
    fun range(descriptor: Descriptor, offset: Long, length: Long?): InputStream? {
        val cached = quietly { cache.open(descriptor) } ?: return null
        try {
            cached.skipNBytes(offset)
        } catch (_: IOException) {
            // shorter than the offset: not the blob, the registry answers
            closeQuietly(cached)
            return null
        }
        return CachedRange(if (length == null) cached else LimitedInputStream(cached, length))
    }

    /**
     * [network], the download of [descriptor] (its size as far as known), verified against its digest and copied into
     * a [BlobCache.Writer] of the cache as it is read; [network] itself if the cache stores nothing for it.
     */
    fun caching(network: InputStream, descriptor: Descriptor, size: Long?): DigestingInputStream {
        val writer = quietly { cache.writer(descriptor) }
        val content = writer?.let { CacheTee(network, it) } ?: network
        val stream = size?.let { DigestingInputStream(content, descriptor.digest, it) } ?: DigestingInputStream(content, descriptor.digest)
        if (content is CacheTee) stream.onVerification { ok -> if (ok) content.commit() else content.abort() }
        return stream
    }

    private inline fun <T> quietly(block: () -> T): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (@Suppress("TooGenericExceptionCaught") _: RuntimeException) {
        // a cache failing in any other way is a miss as well, the read goes on without it
        null
    }
}

/** A stream that can tell whether a [BlobCache] served it instead of the registry. */
internal interface CacheOrigin {
    /** Whether the content comes from the client's [BlobCache]. */
    val fromCache: Boolean
}

/** Whether this blob stream was served by a [BlobCache], see [CacheOrigin]. */
internal fun InputStream.isFromCache(): Boolean = when (this) {
    is DigestingInputStream -> fromCache
    is CacheOrigin -> fromCache
    else -> false
}

/** A range of a cached blob, see [RegistryClient.blobRange]. */
private class CachedRange(input: InputStream) :
    FilterInputStream(input),
    CacheOrigin {
    override val fromCache: Boolean get() = true

    override fun markSupported(): Boolean = false
}

/**
 * Copies what is read from [input] to [writer]. [commit] hands it over once the reader verified the whole blob; closing
 * before that, or a failing read, aborts it. A failing write stops writing, reading goes on. A lock orders the writes
 * against a commit or an abort from another thread (a cancelled transfer closes its stream there).
 */
private class CacheTee(input: InputStream, writer: BlobCache.Writer) : FilterInputStream(input) {
    private val lock = ReentrantLock()
    private var writer: BlobCache.Writer? = writer

    /** Closed while a write was running: that write's thread aborts, so closing never waits for the cache. */
    @Volatile
    private var closed = false

    override fun read(): Int {
        val value = failing { super.read() }
        if (value >= 0) copy(byteArrayOf(value.toByte()), 0, 1)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val read = failing { super.read(b, off, len) }
        if (read > 0) copy(b, off, read)
        return read
    }

    // skipped bytes are read, so the copy stays complete
    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        val buffer = ByteArray(minOf(n, SKIP_BUFFER.toLong()).toInt())
        val read = read(buffer, 0, buffer.size)
        return if (read < 0) 0 else read.toLong()
    }

    override fun markSupported(): Boolean = false

    private inline fun failing(block: () -> Int): Int = try {
        block()
    } catch (e: Throwable) {
        abort()
        throw e
    }

    private fun copy(b: ByteArray, off: Int, len: Int): Unit = lock.withLock {
        val current = writer ?: return
        try {
            current.write(b, off, len)
            if (closed) dropLocked(current)
        } catch (_: IOException) {
            dropLocked(current)
        } catch (@Suppress("TooGenericExceptionCaught") _: RuntimeException) {
            // a broken cache: the read goes on without it
            dropLocked(current)
        }
    }

    /** The blob was verified: hands the content to the cache. */
    fun commit(): Unit = lock.withLock {
        val current = writer ?: return
        writer = null
        try {
            current.commit()
        } catch (_: IOException) {
            // not cached, the read has its content anyway
        } catch (@Suppress("TooGenericExceptionCaught") _: RuntimeException) {
            // not cached, the read has its content anyway
        }
    }

    /** Drops what was written, unless it was committed. */
    fun abort() = lock.withLock { writer?.let(::dropLocked) }

    private fun dropLocked(current: BlobCache.Writer) {
        writer = null
        try {
            current.abort()
        } catch (@Suppress("TooGenericExceptionCaught") _: RuntimeException) {
            // abort must not throw; a cache that does anyway does not fail the read
        }
    }

    override fun close() {
        try {
            super.close()
        } finally {
            closed = true
            // a write in progress on the reading thread aborts when it is done
            if (lock.tryLock()) {
                try {
                    writer?.let(::dropLocked)
                } finally {
                    lock.unlock()
                }
            }
        }
    }

    private companion object {
        const val SKIP_BUFFER = 64 * 1024
    }
}

private fun closeQuietly(input: InputStream) {
    try {
        input.close()
    } catch (_: IOException) {
        // a cached stream that cannot be closed is dropped anyway
    }
}
