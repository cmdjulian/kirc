package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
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
import java.util.Locale
import kotlin.io.path.name

/** The default limit of the blob cache: 10 GiB. */
internal const val DEFAULT_CACHE_MAX_BYTES: Long = 10L shl 30

/** The environment variable that limits the blob cache, e.g. `500M` or `20G`; `0` stops adding blobs. */
internal const val CACHE_MAX_ENV: String = "KIRC_CACHE_MAX"

/** How long a temporary file of an unfinished write is kept before a prune removes it (its process died). */
private const val STALE_TEMP_MILLIS: Long = 60 * 60 * 1000L
private const val TEMP_SUFFIX = ".tmp"

/**
 * The blobs (layers and configs) kirc read from registries, kept on disk under [root] as `sha256/<hex>`, so a second
 * read of the same blob costs no download. It is the [BlobCache] of the registry clients the commands create: the
 * library reads every blob through it, verifies cached blobs like downloads (a mismatch is [invalidated][invalidate])
 * and hands it a download as it streams in ([writer]), committing it only once the whole blob matched its digest.
 * Manifests are never cached: tags move, and a manifest is small.
 *
 * A download is written into a temporary file next to its place and moved into place atomically on commit; an aborted
 * one is deleted. Several kirc processes can share the cache: a blob two of them add is written twice and moved into
 * place by both, with the same content.
 *
 * The cache is bounded by [maxBytes] (least recently used blobs are evicted after each added blob: a hit touches the
 * file's modification time); `0` reads the cache but adds nothing. No I/O error of the cache fails a read: the blob
 * is downloaded as without a cache.
 */
internal class DiskBlobCache(
    val root: Path,
    val maxBytes: Long = DEFAULT_CACHE_MAX_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) : BlobCache {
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

    override fun open(descriptor: Descriptor): InputStream? {
        val file = lookup(descriptor) ?: return null
        return try {
            Files.newInputStream(file)
        } catch (_: IOException) {
            // evicted or unreadable since the lookup: downloaded as without a cache
            null
        }
    }

    /** Whether blob [descriptor] would be added: a SHA-256 blob not larger than the limit (0 adds nothing). */
    fun accepts(descriptor: Descriptor): Boolean = maxBytes > 0 && fileOf(descriptor.digest) != null && descriptor.size in 0..maxBytes

    override fun writer(descriptor: Descriptor): BlobCache.Writer? {
        if (!accepts(descriptor)) return null
        val temp = try {
            Files.createDirectories(dir)
            Files.createTempFile(dir, descriptor.digest.hex, TEMP_SUFFIX)
        } catch (_: IOException) {
            return null
        }
        val out = try {
            Files.newOutputStream(temp)
        } catch (_: IOException) {
            deleteQuietly(temp)
            return null
        }
        return TempFileWriter(temp, out, descriptor)
    }

    override fun invalidate(descriptor: Descriptor) {
        fileOf(descriptor.digest)?.let(::deleteQuietly)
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

    /**
     * The download of [descriptor] into the temporary file [temp] through [out]: moved into place on [commit] (the
     * library verified the digest; a size other than the descriptor's is dropped), deleted on [abort].
     */
    private inner class TempFileWriter(private val temp: Path, private val out: OutputStream, private val descriptor: Descriptor) :
        BlobCache.Writer {
        private var bytes = 0L

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            out.write(bytes, offset, length)
            this.bytes += length
        }

        override fun commit() {
            val closed = try {
                out.close()
                true
            } catch (_: IOException) {
                false
            }
            if (closed && bytes == descriptor.size) commit(temp, descriptor.digest) else deleteQuietly(temp)
        }

        override fun abort() {
            try {
                out.close()
            } catch (_: IOException) {
                // deleted anyway
            }
            deleteQuietly(temp)
        }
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

    override fun toString(): String = "DiskBlobCache($root, maxBytes=$maxBytes)"

    companion object {
        /** The cache directory of the user: `blobs` in [userCacheDir], or null without a home directory. */
        fun defaultRoot(
            env: Map<String, String> = System.getenv(),
            userHome: String? = System.getProperty("user.home"),
            osName: String = System.getProperty("os.name").orEmpty(),
        ): Path? = userCacheDir(env, userHome, osName)?.resolve("blobs")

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
        ): DiskBlobCache? {
            val dir = root ?: defaultRoot(env, userHome) ?: return null
            val max = env[CACHE_MAX_ENV]?.takeIf { it.isNotBlank() }?.let { raw ->
                parseCacheSize(raw) ?: throw InvalidRequestException("$CACHE_MAX_ENV=$raw is no size, use e.g. 500M, 20G or 0")
            } ?: DEFAULT_CACHE_MAX_BYTES
            return DiskBlobCache(dir, max)
        }
    }
}

/** [cache] without adding blobs: it is read, but [BlobCache.writer] gives `null`. */
internal fun BlobCache.readOnly(): BlobCache = this as? ReadOnlyBlobCache ?: ReadOnlyBlobCache(this)

private class ReadOnlyBlobCache(private val cache: BlobCache) : BlobCache by cache {
    override fun writer(descriptor: Descriptor): BlobCache.Writer? = null

    override fun toString(): String = "ReadOnlyBlobCache($cache)"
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

/** Deletes [file]; whether it was there. */
private fun deleteQuietly(file: Path): Boolean = try {
    Files.deleteIfExists(file)
} catch (_: IOException) {
    false
}
