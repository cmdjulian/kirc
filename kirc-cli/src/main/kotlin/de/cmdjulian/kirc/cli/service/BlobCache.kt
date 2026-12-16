package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import kotlin.io.path.name

/** The default limit of the blob cache: 10 GiB. */
internal const val DEFAULT_CACHE_MAX_BYTES: Long = 10L shl 30

/** The environment variable that limits the blob cache, e.g. `500M` or `20G`; `0` stops adding blobs. */
internal const val CACHE_MAX_ENV: String = "KIRC_CACHE_MAX"

/** How long a temporary file of an unfinished write is kept before a prune removes it (its process died). */
private const val STALE_TEMP_MILLIS: Long = 60 * 60 * 1000L
private const val TEMP_SUFFIX = ".tmp"
private const val SKIP_BUFFER = 64 * 1024

/**
 * At most this much of a blob is still read when its stream is closed, so it can be cached: a decompressor stops
 * before the end of the compressed stream (a gzip trailer, the padding of a tar), a walk that stops early leaves more.
 */
private const val DRAIN_LIMIT_BYTES: Long = 1L shl 20

/**
 * The blobs (layers and configs) kirc read from registries, kept on disk under [root] as `sha256/<hex>`, so a second
 * read of the same blob costs no download. Manifests are never cached: tags move, and a manifest is small.
 *
 * A blob is added while it streams from the registry: into a temporary file next to its place, whose SHA-256 is checked
 * against the digest when the blob was read to its end, then moved into place atomically; a blob read only partly, or
 * whose content does not match, is discarded. Several kirc processes can share the cache: a blob two of them add is
 * written twice and moved into place by both, with the same content. A cached blob is trusted as it is
 * (content-addressed, only its size is checked) and read from disk.
 *
 * The cache is bounded by [maxBytes] (least recently used blobs are evicted after each added blob: a hit touches the
 * file's modification time); `0` reads the cache but adds nothing. No I/O error of the cache fails a read: the blob
 * is downloaded as without a cache.
 */
internal class BlobCache(
    val root: Path,
    val maxBytes: Long = DEFAULT_CACHE_MAX_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dir: Path = root.resolve(Digest.Algorithm.SHA256.value)

    /** The file of [digest], `null` for an algorithm other than SHA-256 (not cached). */
    private fun fileOf(digest: Digest): Path? = if (digest.algorithm == Digest.Algorithm.SHA256) dir.resolve(digest.hex) else null

    /**
     * The cached file of blob [descriptor], `null` if it is not cached. A hit counts as a use (its modification time
     * is set to now); a file of another size than the descriptor's counts as a miss (a manifest naming a wrong size
     * does not evict it; a download replaces it).
     */
    fun lookup(descriptor: Descriptor): Path? {
        val file = fileOf(descriptor.digest) ?: return null
        return try {
            when {
                !Files.isRegularFile(file) -> null
                descriptor.size >= 0 && Files.size(file) != descriptor.size -> null
                else -> file.also(::touch)
            }
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Blob [descriptor]: the cached file on a hit (a [CachedBlobStream]), else what [network] opens; with [write] a
     * network read is added to the cache when it is read to its end and matches the digest.
     */
    fun open(descriptor: Descriptor, write: Boolean, network: () -> InputStream): InputStream {
        lookup(descriptor)?.let { file ->
            try {
                return CachedBlobStream(Files.newInputStream(file), file, descriptor.digest)
            } catch (_: IOException) {
                // evicted or unreadable since the lookup: downloaded as without a cache
            }
        }
        val input = network()
        return if (write) adding(descriptor, input) else input
    }

    /** Whether blob [descriptor] would be added: a SHA-256 blob not larger than the limit (0 adds nothing). */
    fun accepts(descriptor: Descriptor): Boolean = maxBytes > 0 && fileOf(descriptor.digest) != null && descriptor.size in 0..maxBytes

    /** [input], the content of [descriptor], copied into the cache as it is read, see [open]. */
    fun adding(descriptor: Descriptor, input: InputStream): InputStream {
        if (!accepts(descriptor)) return input
        val temp = try {
            Files.createDirectories(dir)
            Files.createTempFile(dir, descriptor.digest.hex, TEMP_SUFFIX)
        } catch (_: IOException) {
            return input
        }
        val out = try {
            Files.newOutputStream(temp)
        } catch (_: IOException) {
            deleteQuietly(temp)
            return input
        }
        return CachingInputStream(input, out, temp, descriptor)
    }

    /** Moves the verified [temp] file of [digest] into place and evicts down to the limit. */
    private fun commit(temp: Path, digest: Digest) {
        val target = fileOf(digest)
        if (target == null) {
            deleteQuietly(temp)
            return
        }
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
            touch(target)
        } catch (_: FileAlreadyExistsException) {
            // another process added it first, with the same content
        } catch (_: IOException) {
            // not cached: the blob was read anyway
        } finally {
            deleteQuietly(temp)
        }
        evict(maxBytes)
    }

    /** The blobs in the cache and their total size. */
    fun stats(): CacheStats {
        val entries = entries()
        return CacheStats(entries.size, entries.sumOf { it.size })
    }

    /**
     * Removes the least recently used blobs until the cache holds at most [limit] bytes, and temporary files whose write
     * stopped more than an hour ago. Files another process removes at the same time are skipped.
     */
    fun evict(limit: Long = maxBytes): PruneResult {
        removeStaleTemps()
        val entries = entries().sortedBy { it.lastUsed }
        var total = entries.sumOf { it.size }
        var removed = 0
        var freed = 0L
        for (entry in entries) {
            if (total <= limit) break
            if (deleteQuietly(entry.file)) {
                removed++
                freed += entry.size
            }
            total -= entry.size
        }
        return PruneResult(removed, freed, entries.size - removed, total)
    }

    private fun entries(): List<Entry> = try {
        if (!Files.isDirectory(dir)) {
            emptyList()
        } else {
            Files.list(dir).use { files ->
                files.toList().filter { !it.name.endsWith(TEMP_SUFFIX) }.mapNotNull { file ->
                    try {
                        if (Files.isRegularFile(file)) Entry(file, Files.size(file), Files.getLastModifiedTime(file).toMillis()) else null
                    } catch (_: IOException) {
                        null
                    }
                }
            }
        }
    } catch (_: IOException) {
        emptyList()
    }

    private fun removeStaleTemps() {
        try {
            if (!Files.isDirectory(dir)) return
            val now = clock()
            Files.list(dir).use { files ->
                files.toList().filter { it.name.endsWith(TEMP_SUFFIX) }.forEach { temp ->
                    val modified = runCatching { Files.getLastModifiedTime(temp).toMillis() }.getOrDefault(now)
                    if (now - modified > STALE_TEMP_MILLIS) deleteQuietly(temp)
                }
            }
        } catch (_: IOException) {
            // nothing to clean up
        }
    }

    private fun touch(file: Path) {
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(clock()))
        } catch (_: IOException) {
            // a read-only cache is still read
        }
    }

    private class Entry(val file: Path, val size: Long, val lastUsed: Long)

    /**
     * Copies what is read from [input] (the content of [descriptor]) to [out], the temporary file [temp], and hashes it.
     * Once the whole blob was read (its end, or as many bytes as it has when closed), a matching digest moves it into
     * the cache; anything else (closed early, a failed write, a mismatch) deletes it. Reading is never affected. A
     * stream closed less than [DRAIN_LIMIT_BYTES] before its end is read to the end first.
     */
    private inner class CachingInputStream(
        input: InputStream,
        private val out: OutputStream,
        private val temp: Path,
        private val descriptor: Descriptor,
    ) : FilterInputStream(input) {
        private val hash: MessageDigest = descriptor.digest.algorithm.newMessageDigest()
        private var bytes = 0L
        private var writing = true
        private var finished = false

        override fun read(): Int {
            val value = failing { super.read() }
            if (value < 0) finish() else copy(byteArrayOf(value.toByte()), 0, 1)
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val read = failing { super.read(b, off, len) }
            if (read < 0) finish() else copy(b, off, read)
            return read
        }

        /** Runs the read [block]; a read that fails (e.g. the download's own digest check) leaves the blob uncached. */
        private inline fun failing(block: () -> Int): Int = try {
            block()
        } catch (e: Throwable) {
            writing = false
            throw e
        }

        // skipped bytes are read, so the copy stays complete
        override fun skip(n: Long): Long {
            if (n <= 0) return 0
            val buffer = ByteArray(minOf(n, SKIP_BUFFER.toLong()).toInt())
            val read = read(buffer, 0, buffer.size)
            return if (read < 0) 0 else read.toLong()
        }

        override fun markSupported(): Boolean = false

        override fun close() {
            try {
                if (!finished) drainRest()
            } finally {
                try {
                    super.close()
                } finally {
                    finish()
                }
            }
        }

        /** Reads the last bytes a decompressor left, see [DRAIN_LIMIT_BYTES]; a failure only leaves the blob uncached. */
        private fun drainRest() {
            val rest = descriptor.size - bytes
            if (!writing || rest !in 1..DRAIN_LIMIT_BYTES || Thread.currentThread().isInterrupted) return
            val buffer = ByteArray(SKIP_BUFFER)
            try {
                while (!finished && read(buffer, 0, buffer.size) >= 0) {
                    // read() copies and hashes; its end commits
                }
            } catch (_: IOException) {
                writing = false
            } catch (_: KircException) {
                // a download that fails at its end (a digest mismatch): the read already got what it wanted
                writing = false
            } catch (@Suppress("TooGenericExceptionCaught") _: RuntimeException) {
                // anything else of the transport: closing must not fail a read that has what it wanted
                writing = false
            }
        }

        private fun copy(b: ByteArray, off: Int, len: Int) {
            bytes += len
            if (!writing || len == 0) return
            try {
                out.write(b, off, len)
                hash.update(b, off, len)
            } catch (_: IOException) {
                // disk full or the like: the blob is read on without caching it
                writing = false
            }
        }

        private fun finish() {
            if (finished) return
            finished = true
            val closed = try {
                out.close()
                true
            } catch (_: IOException) {
                false
            }
            val complete = writing && closed && bytes == descriptor.size
            if (complete && Digest(descriptor.digest.algorithm, hex(hash.digest())) == descriptor.digest) {
                commit(temp, descriptor.digest)
            } else {
                deleteQuietly(temp)
            }
        }
    }

    companion object {
        /**
         * The cache directory of the user: `$XDG_CACHE_HOME/kirc/blobs`, else `~/.cache/kirc/blobs` (the home from
         * `$HOME`, else the `user.home` property), or null without either.
         */
        fun defaultRoot(env: Map<String, String> = System.getenv(), userHome: String? = System.getProperty("user.home")): Path? {
            env["XDG_CACHE_HOME"]?.takeIf { it.isNotBlank() }?.let { return Path.of(it, "kirc", "blobs") }
            val home = env["HOME"]?.takeIf { it.isNotBlank() } ?: userHome?.takeIf { it.isNotBlank() } ?: return null
            return Path.of(home, ".cache", "kirc", "blobs")
        }

        /**
         * The cache at [root] (default: [defaultRoot]) with the limit of [CACHE_MAX_ENV] (default 10 GiB); `null` when
         * there is no home directory to put it in.
         *
         * @throws InvalidRequestException if [CACHE_MAX_ENV] is no size
         */
        fun fromEnvironment(
            root: Path? = null,
            env: Map<String, String> = System.getenv(),
            userHome: String? = System.getProperty("user.home"),
        ): BlobCache? {
            val dir = root ?: defaultRoot(env, userHome) ?: return null
            val max = env[CACHE_MAX_ENV]?.takeIf { it.isNotBlank() }?.let { raw ->
                parseCacheSize(raw) ?: throw InvalidRequestException("$CACHE_MAX_ENV=$raw is no size, use e.g. 500M, 20G or 0")
            } ?: DEFAULT_CACHE_MAX_BYTES
            return BlobCache(dir, max)
        }
    }
}

/**
 * A blob read from the [BlobCache] [file], not downloaded: a progress view shows it as cached. A read to its end is
 * checked against [digest]: content that changed on disk is removed from the cache and fails the read with a
 * [DigestMismatchException] (the next read downloads it again).
 */
internal class CachedBlobStream(input: InputStream, private val file: Path? = null, private val digest: Digest? = null) :
    FilterInputStream(input) {
    private val hash: MessageDigest? = digest?.algorithm?.newMessageDigest()
    private var checked = false

    override fun read(): Int {
        val value = super.read()
        if (value < 0) check() else hash?.update(value.toByte())
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val read = super.read(b, off, len)
        if (read < 0) {
            check()
        } else if (read > 0) {
            hash?.update(b, off, read)
        }
        return read
    }

    // skipped bytes are read, so the check stays complete
    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        val buffer = ByteArray(minOf(n, SKIP_BUFFER.toLong()).toInt())
        val read = read(buffer, 0, buffer.size)
        return if (read < 0) 0 else read.toLong()
    }

    override fun markSupported(): Boolean = false

    private fun check() {
        val hash = hash ?: return
        val expected = digest ?: return
        if (checked) return
        checked = true
        val actual = Digest(expected.algorithm, hex(hash.digest()))
        if (actual != expected) {
            file?.let(::deleteQuietly)
            throw DigestMismatchException(expected, actual)
        }
    }
}

/** How an operation uses the blob cache: it reads [cache], and adds downloaded blobs to it with [write]. */
internal class CacheUse(val cache: BlobCache, val write: Boolean = true) {
    /** Blob [descriptor] through the cache, see [BlobCache.open]. */
    fun open(descriptor: Descriptor, network: () -> InputStream): InputStream = cache.open(descriptor, write, network)

    override fun toString(): String = "CacheUse(${cache.root}, write=$write)"
}

/** The [count] of blobs in the cache and their total [bytes]. */
internal data class CacheStats(val count: Int, val bytes: Long)

/** What a prune [removed] (and the bytes it [freed]) and what [remaining] blobs of [remainingBytes] are left. */
internal data class PruneResult(val removed: Int, val freed: Long, val remaining: Int, val remainingBytes: Long)

private val SIZE = Regex("""(\d+(?:\.\d+)?)\s*(?:([kmgt])(?:i?b)?|b)?""", RegexOption.IGNORE_CASE)

/**
 * The size [raw] names in bytes: a number with an optional binary unit `K`, `M`, `G` or `T` (`KB`, `KiB`, ... too, all
 * 1024-based), e.g. `500M`, `20G`, `1.5G`, `0`; `null` if it is none.
 */
internal fun parseCacheSize(raw: String): Long? {
    val match = SIZE.matchEntire(raw.trim()) ?: return null
    val shift = when (match.groupValues[2].lowercase(Locale.ROOT)) {
        "k" -> 10
        "m" -> 20
        "g" -> 30
        "t" -> 40
        else -> 0
    }
    return try {
        BigDecimal(match.groupValues[1]).multiply(BigDecimal.valueOf(1L shl shift)).setScale(0, RoundingMode.DOWN).longValueExact()
    } catch (_: ArithmeticException) {
        null
    }
}

private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)

/** Deletes [file]; whether it was there. */
private fun deleteQuietly(file: Path): Boolean = try {
    Files.deleteIfExists(file)
} catch (_: IOException) {
    false
}
