package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The blob reads of a [RegistryClient] through its [BlobCache]: hits are verified like downloads (a mismatch is
 * [invalidated][BlobCache.invalidate]), downloads are teed into a [BlobCache.Writer] and committed once verified.
 * Nothing the cache throws fails a read. Streams of the cache stop working when the client is [closed] or the reading
 * thread is interrupted, like the downloads they replace.
 */
internal class CacheReads(private val cache: BlobCache, private val closed: () -> Boolean) {
    /** The verifying stream of the cached content of [descriptor] of [repository], `null` on a miss. */
    fun hit(repository: RepositoryRef, descriptor: Descriptor): DigestingInputStream? {
        val cached = quietly { cache.open(repository, descriptor) } ?: return null
        val guarded = Guarded(cached, closed)
        val stream = if (descriptor.size >= 0) {
            DigestingInputStream(guarded, descriptor.digest, descriptor.size)
        } else {
            DigestingInputStream(guarded, descriptor.digest)
        }
        stream.fromCache = true
        stream.onVerification { ok -> if (!ok) invalidate(repository, descriptor) }
        return stream
    }

    /** Tells the cache that what it returned for [descriptor] of [repository] is not that blob. */
    fun invalidate(repository: RepositoryRef, descriptor: Descriptor) {
        quietly { cache.invalidate(repository, descriptor) }
    }

    /**
     * The cached content of [descriptor] of [repository] from [offset], at most [length] bytes (`null`: to its end);
     * `null` on a miss. Not verified, like a range of the registry.
     */
    fun range(repository: RepositoryRef, descriptor: Descriptor, offset: Long, length: Long?): InputStream? {
        val cached = quietly { cache.open(repository, descriptor) } ?: return null
        val guarded = Guarded(cached, closed)
        try {
            guarded.skipNBytes(offset)
        } catch (_: IOException) {
            // shorter than the offset: not the blob, the registry answers
            closeQuietly(guarded)
            return null
        } catch (e: Throwable) {
            // closed or interrupted while skipping
            closeQuietly(guarded)
            throw e
        }
        return CachedRange(if (length == null) guarded else LimitedInputStream(guarded, length))
    }

    /**
     * [network], the download of [descriptor] from [repository] (its size as far as known), verified against its
     * digest and copied into a [BlobCache.Writer] of the cache as it is read; [network] itself if the cache stores
     * nothing for it.
     */
    fun caching(network: InputStream, repository: RepositoryRef, descriptor: Descriptor, size: Long?): DigestingInputStream {
        val writer = quietly { cache.writer(repository, descriptor) }
        val content = writer?.let { CacheTee(network, it) } ?: network
        val stream = size?.let { DigestingInputStream(content, descriptor.digest, it) } ?: DigestingInputStream(content, descriptor.digest)
        if (content is CacheTee) stream.onVerification { ok -> if (ok) content.commit() else content.abort() }
        return stream
    }
}

private inline fun <T> quietly(block: () -> T): T? = try {
    block()
} catch (_: IOException) {
    null
} catch (@Suppress("TooGenericExceptionCaught") _: RuntimeException) {
    // a cache failing in any other way is a miss as well, the read goes on without it
    null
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

/**
 * A stream of the cache: every read fails with `IllegalStateException` once the client is [closed] and with
 * `InterruptedException` when the reading thread is interrupted (also when the interrupt closed a file channel, a
 * [ClosedByInterruptException]), as a download would; the exception is never wrapped, so a transfer sees a cancel.
 */
private class Guarded(input: InputStream, private val closed: () -> Boolean) : FilterInputStream(input) {
    override fun read(): Int = guard { super.read() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = guard { super.read(b, off, len) }

    override fun skip(n: Long): Long = guard { super.skip(n) }

    override fun available(): Int = guard { super.available() }

    override fun markSupported(): Boolean = false

    private inline fun <T> guard(block: () -> T): T {
        check(!closed()) { "client is closed" }
        if (Thread.interrupted()) throw InterruptedException("interrupted while reading a cached blob")
        return try {
            block()
        } catch (e: ClosedByInterruptException) {
            throw InterruptedException(e.message).apply { initCause(e) }
        }
    }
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
 * before that, or a failing read, aborts it. A failing write stops writing, reading goes on.
 *
 * Every call of the writer runs on a reading thread: [close] from another thread (a cancelled transfer closes its
 * stream there) only marks the tee closed. The read that is running then aborts once it returns; without a running
 * read a virtual thread aborts, so the closing thread never waits for the cache. A lock orders writes, the commit and
 * the abort, and the writer is dropped by the first of them that ends it.
 */
private class CacheTee(input: InputStream, writer: BlobCache.Writer) : FilterInputStream(input) {
    private val lock = ReentrantLock()

    @Volatile
    private var writer: BlobCache.Writer? = writer

    @Volatile
    private var closed = false

    /** The threads reading right now (0 or 1 for a stream read by one thread at a time). */
    @Volatile
    private var reading: Thread? = null

    /** The thread that read last; a close from it aborts right away. */
    @Volatile
    private var reader: Thread? = Thread.currentThread()

    override fun read(): Int = reading {
        val value = super.read()
        if (value >= 0) copy(byteArrayOf(value.toByte()), 0, 1)
        value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int = reading {
        val read = super.read(b, off, len)
        if (read > 0) copy(b, off, read)
        read
    }

    // skipped bytes are read, so the copy stays complete
    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        val buffer = ByteArray(minOf(n, SKIP_BUFFER.toLong()).toInt())
        val read = read(buffer, 0, buffer.size)
        return if (read < 0) 0 else read.toLong()
    }

    override fun markSupported(): Boolean = false

    private inline fun reading(block: () -> Int): Int {
        val current = Thread.currentThread()
        reader = current
        reading = current
        try {
            return block()
        } catch (e: Throwable) {
            abort()
            throw e
        } finally {
            reading = null
            // closed from another thread while this read ran: the abort is this thread's job
            if (closed) abort()
        }
    }

    private fun copy(b: ByteArray, off: Int, len: Int): Unit = lock.withLock {
        val current = writer ?: return
        try {
            current.write(b, off, len)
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
    fun abort() {
        if (writer == null) return
        lock.withLock { writer?.let(::dropLocked) }
    }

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
            val current = Thread.currentThread()
            when {
                writer == null -> Unit

                // closed by its reader: nobody else will read, abort now
                reader === current && reading == null -> abort()

                // a read is running on another thread: it aborts when it returns (see reading)
                reading != null -> Unit

                // closed from another thread with no read running: abort without making this thread wait
                else -> Thread.ofVirtual().name("kirc-cache-abort").start(::abort)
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
