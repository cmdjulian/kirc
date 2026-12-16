package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldNotBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.random.Random

class BlobCacheTest {
    @TempDir
    lateinit var dir: Path

    private var now = 1_000_000L
    private var downloads = 0

    private fun cache(maxBytes: Long = DEFAULT_CACHE_MAX_BYTES) = BlobCache(dir.resolve("blobs"), maxBytes) { now }

    private fun blob(size: Int, seed: Int = size): Pair<Descriptor, ByteArray> {
        val bytes = Random(seed).nextBytes(size)
        return Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(bytes), size.toLong()) to bytes
    }

    private fun network(bytes: ByteArray): () -> InputStream = {
        downloads++
        ByteArrayInputStream(bytes)
    }

    private fun BlobCache.read(descriptor: Descriptor, bytes: ByteArray, write: Boolean = true): ByteArray =
        open(descriptor, write, network(bytes)).use { it.readAllBytes() }

    private fun file(descriptor: Descriptor): Path = dir.resolve("blobs/sha256/${descriptor.digest.hex}")

    @Test
    fun `a blob read to its end is cached and read from the cache the next time`() {
        val cache = cache()
        val (descriptor, bytes) = blob(1000)

        cache.read(descriptor, bytes) shouldBe bytes
        downloads shouldBe 1
        Files.readAllBytes(file(descriptor)) shouldBe bytes

        val again = cache.open(descriptor, write = true, network(bytes))
        again.shouldBeInstanceOf<CachedBlobStream>()
        again.use { it.readAllBytes() } shouldBe bytes
        downloads shouldBe 1
        cache.stats() shouldBe CacheStats(1, 1000)
    }

    @Test
    fun `a read without write uses the cache but adds nothing`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)

        cache.read(descriptor, bytes, write = false) shouldBe bytes
        cache.lookup(descriptor).shouldBeNull()

        cache.read(descriptor, bytes)
        cache.open(descriptor, write = false, network(bytes)).shouldBeInstanceOf<CachedBlobStream>().close()
        downloads shouldBe 2
    }

    @Test
    fun `content that does not match its digest is not cached`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        val wrong = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }

        cache.read(descriptor, wrong) shouldBe wrong

        cache.lookup(descriptor).shouldBeNull()
        cache.stats() shouldBe CacheStats(0, 0)
        Files.list(dir.resolve("blobs/sha256")).use { it.count() } shouldBe 0
    }

    @Test
    fun `a failing download is not cached and fails as without the cache`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        val failing = object : InputStream() {
            private val input = ByteArrayInputStream(bytes)

            override fun read(): Int = input.read().also { if (it < 0) throw DigestMismatchException(descriptor.digest, null) }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                input.read(b, off, len).also { if (it < 0) throw DigestMismatchException(descriptor.digest, null) }
        }

        shouldThrow<DigestMismatchException> { cache.open(descriptor, true) { failing }.use { it.readAllBytes() } }

        cache.lookup(descriptor).shouldBeNull()
    }

    @Test
    fun `a stream closed early is not cached, one closed just before its end is read to its end`() {
        val cache = cache()
        val (large, largeBytes) = blob(3 shl 20)
        cache.open(large, true, network(largeBytes)).use { it.readNBytes(10) }
        cache.lookup(large).shouldBeNull()

        val (small, smallBytes) = blob(4096)
        cache.open(small, true, network(smallBytes)).use { it.readNBytes(4000) }
        Files.readAllBytes(file(small)) shouldBe smallBytes
    }

    @Test
    fun `skipped bytes are cached too`() {
        val cache = cache()
        val (descriptor, bytes) = blob(500)

        cache.open(descriptor, true, network(bytes)).use { input ->
            input.skip(200) shouldBe 200
            input.read() shouldBe (bytes[200].toInt() and 0xFF)
            input.markSupported().shouldBeFalse()
            input.readAllBytes().size shouldBe 299
            input.skip(10) shouldBe 0
            input.read() shouldBe -1
        }

        Files.readAllBytes(file(descriptor)) shouldBe bytes
    }

    @Test
    fun `the least recently used blobs are evicted over the limit`() {
        val cache = cache(maxBytes = 250)
        val (first, firstBytes) = blob(100, 1)
        val (second, secondBytes) = blob(100, 2)
        val (third, thirdBytes) = blob(100, 3)

        cache.read(first, firstBytes)
        now += 1000
        cache.read(second, secondBytes)
        now += 1000
        cache.lookup(first).shouldNotBeNull() // a hit counts as a use
        now += 1000
        cache.read(third, thirdBytes)

        cache.lookup(second).shouldBeNull()
        cache.lookup(first).shouldNotBeNull()
        cache.lookup(third).shouldNotBeNull()
        cache.stats() shouldBe CacheStats(2, 200)
    }

    @Test
    fun `nothing is added with a limit of 0, nor a blob larger than the limit or of another algorithm`() {
        val (descriptor, bytes) = blob(100)
        cache(maxBytes = 0).read(descriptor, bytes)
        cache(maxBytes = 0).lookup(descriptor).shouldBeNull()

        cache(maxBytes = 99).accepts(descriptor).shouldBeFalse()
        cache(maxBytes = 100).accepts(descriptor).shouldBeTrue()

        val sha512 = Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(bytes, Digest.Algorithm.SHA512), 100)
        cache().accepts(sha512).shouldBeFalse()
        cache().read(sha512, bytes) shouldBe bytes
        cache().lookup(sha512).shouldBeNull()
    }

    @Test
    fun `a cached file of the wrong size is a miss and replaced by the next download`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        cache.read(descriptor, bytes)
        Files.write(file(descriptor), bytes.copyOf(50))

        cache.lookup(descriptor).shouldBeNull()
        cache.read(descriptor, bytes) shouldBe bytes
        downloads shouldBe 2
        Files.readAllBytes(file(descriptor)) shouldBe bytes
    }

    @Test
    fun `a cached file whose content changed fails its read once and is removed`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        cache.read(descriptor, bytes)
        Files.write(file(descriptor), bytes.copyOf().also { it[10] = (it[10] + 1).toByte() })

        shouldThrow<DigestMismatchException> { cache.read(descriptor, bytes) }
        Files.exists(file(descriptor)).shouldBeFalse()
        cache.read(descriptor, bytes) shouldBe bytes
        downloads shouldBe 2

        // a partial read is not checked, skipping reads through
        cache.open(descriptor, true, network(bytes)).use { input ->
            input.markSupported().shouldBeFalse()
            input.skip(0) shouldBe 0
            input.skip(50) shouldBe 50
            input.read() shouldBe (bytes[50].toInt() and 0xFF)
            input.readAllBytes().size shouldBe 49
            input.read() shouldBe -1
        }
    }

    @Test
    fun `an unwritable cache only downloads`() {
        Files.writeString(dir.resolve("blobs"), "not a directory")
        val cache = cache()
        val (descriptor, bytes) = blob(100)

        val input = cache.open(descriptor, true, network(bytes))
        input.shouldNotBeInstanceOf<CachedBlobStream>()
        input.use { it.readAllBytes() } shouldBe bytes
        cache.stats() shouldBe CacheStats(0, 0)
        cache.evict(0) shouldBe PruneResult(0, 0, 0, 0)
    }

    @Test
    fun `a full disk while writing leaves the blob uncached and the read intact`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        val input = cache.open(descriptor, true, network(bytes))
        // the temporary file disappears under the stream: the move into place fails
        Files.list(dir.resolve("blobs/sha256")).use { files -> files.toList() }.forEach(Files::delete)

        input.use { it.readAllBytes() } shouldBe bytes
        cache.lookup(descriptor).shouldBeNull()
    }

    @Test
    fun `prune evicts down to the limit or everything, and stale temporary files`() {
        val cache = cache(maxBytes = 150)
        val blobs = (1..3).map { blob(100, it) }
        blobs.forEach { (descriptor, bytes) ->
            now += 1000
            // a limit as large as all of them while adding, so prune has something to do
            BlobCache(dir.resolve("blobs")) { now }.read(descriptor, bytes)
        }
        val stale = dir.resolve("blobs/sha256/abc.tmp")
        Files.write(stale, ByteArray(10))
        Files.setLastModifiedTime(stale, FileTime.fromMillis(now - 2 * 60 * 60 * 1000))
        val fresh = dir.resolve("blobs/sha256/def.tmp")
        Files.write(fresh, ByteArray(10))
        Files.setLastModifiedTime(fresh, FileTime.fromMillis(now))

        cache.evict() shouldBe PruneResult(removed = 2, freed = 200, remaining = 1, remainingBytes = 100)
        Files.exists(stale).shouldBeFalse()
        Files.exists(fresh).shouldBeTrue()
        cache.lookup(blobs[2].first).shouldNotBeNull()

        cache.evict(0) shouldBe PruneResult(removed = 1, freed = 100, remaining = 0, remainingBytes = 0)
        cache.stats() shouldBe CacheStats(0, 0)
    }

    @Test
    fun `a blob two readers add at once is cached once`() {
        val cache = cache()
        val (descriptor, bytes) = blob(1000)
        val one = cache.open(descriptor, true, network(bytes))
        val two = cache.open(descriptor, true, network(bytes))

        one.use { it.readAllBytes() }
        two.use { it.readAllBytes() } shouldBe bytes

        cache.stats() shouldBe CacheStats(1, 1000)
    }

    @Test
    fun `a cached file that cannot be opened is downloaded`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        cache.read(descriptor, bytes)
        val file = file(descriptor)
        file.toFile().setReadable(false).shouldBeTrue()
        try {
            if (Files.isReadable(file)) return // running as root: every file is readable
            cache.read(descriptor, bytes) shouldBe bytes
            downloads shouldBe 2
        } finally {
            file.toFile().setReadable(true)
        }
    }

    @Test
    fun `cache sizes parse with binary units`() {
        parseCacheSize("0") shouldBe 0
        parseCacheSize("1024") shouldBe 1024
        parseCacheSize("100b") shouldBe 100
        parseCacheSize("500M") shouldBe (500L shl 20)
        parseCacheSize("20G") shouldBe (20L shl 30)
        parseCacheSize("20gib") shouldBe (20L shl 30)
        parseCacheSize(" 2 KB ") shouldBe 2048
        parseCacheSize("1.5G") shouldBe (3L shl 30) / 2
        parseCacheSize("1T") shouldBe (1L shl 40)
        parseCacheSize("ten").shouldBeNull()
        parseCacheSize("-1").shouldBeNull()
        parseCacheSize("5X").shouldBeNull()
        parseCacheSize("99999999999999999999T").shouldBeNull()
    }

    @Test
    fun `the cache lives under XDG_CACHE_HOME, else the home, with the limit of KIRC_CACHE_MAX`() {
        BlobCache.defaultRoot(mapOf("XDG_CACHE_HOME" to "/x"), "/h") shouldBe Path.of("/x/kirc/blobs")
        BlobCache.defaultRoot(mapOf("HOME" to "/home/u"), "/h", "Linux") shouldBe Path.of("/home/u/.cache/kirc/blobs")
        BlobCache.defaultRoot(emptyMap(), "/h", "Linux") shouldBe Path.of("/h/.cache/kirc/blobs")
        BlobCache.defaultRoot(emptyMap(), null, "Linux").shouldBeNull()

        BlobCache.fromEnvironment(env = emptyMap(), userHome = null).shouldBeNull()
        BlobCache.fromEnvironment(env = mapOf("HOME" to "/home/u"))!!.maxBytes shouldBe DEFAULT_CACHE_MAX_BYTES
        val limited = BlobCache.fromEnvironment(dir, mapOf(CACHE_MAX_ENV to "500M"))!!
        limited.root shouldBe dir
        limited.maxBytes shouldBe (500L shl 20)
        shouldThrow<InvalidRequestException> { BlobCache.fromEnvironment(dir, mapOf(CACHE_MAX_ENV to "lots")) }.message shouldContain
            "KIRC_CACHE_MAX=lots"
    }

    @Test
    fun `a cache use names its directory`() {
        CacheUse(cache(), write = false).toString() shouldContain "write=false"
    }

    @Test
    fun `a read error of the download is no cache error`() {
        val cache = cache()
        val (descriptor, _) = blob(100)
        shouldThrow<IOException> { cache.open(descriptor, true) { throw IOException("down") } }
    }
}
