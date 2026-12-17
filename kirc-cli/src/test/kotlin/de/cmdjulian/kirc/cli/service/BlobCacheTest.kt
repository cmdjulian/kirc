package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.random.Random

/** The repository the tests read from; the disk cache ignores it. */
private val REPO = RepositoryRef(Registry("registry.example"), Repository("app"))

@Timeout(60)
class BlobCacheTest {
    @TempDir
    lateinit var dir: Path

    private var now = 1_000_000L
    private var downloads = 0

    private fun cache(maxBytes: Long = DEFAULT_CACHE_MAX_BYTES) = DiskBlobCache(dir.resolve("blobs"), maxBytes) { now }

    private fun blob(size: Int, seed: Int = size): Pair<Descriptor, ByteArray> {
        val bytes = Random(seed).nextBytes(size)
        return Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(bytes), size.toLong()) to bytes
    }

    /** Reads [descriptor] as the library does: a hit from the cache, else a download committed to the cache. */
    private fun DiskBlobCache.read(descriptor: Descriptor, bytes: ByteArray): ByteArray {
        open(REPO, descriptor)?.use { return it.readAllBytes() }
        downloads++
        writer(REPO, descriptor)?.let { writer ->
            writer.write(bytes, 0, bytes.size)
            writer.commit()
        }
        return bytes
    }

    private fun file(descriptor: Descriptor): Path = dir.resolve("blobs/sha256/${descriptor.digest.hex}")

    private fun temps(): List<Path> = Files.list(dir.resolve("blobs/sha256")).use { files -> files.toList() }.filter {
        it.fileName.toString().endsWith(".tmp")
    }

    @Test
    fun `a committed blob is read from the cache the next time`() {
        val cache = cache()
        val (descriptor, bytes) = blob(1000)

        cache.read(descriptor, bytes) shouldBe bytes
        downloads shouldBe 1
        Files.readAllBytes(file(descriptor)) shouldBe bytes

        cache.read(descriptor, bytes) shouldBe bytes
        downloads shouldBe 1
        cache.stats() shouldBe CacheStats(1, 1000)
        cache.toString() shouldContain dir.resolve("blobs").toString()
    }

    @Test
    fun `a read-only view reads the cache but adds nothing`() {
        val cache = cache()
        val (cached, cachedBytes) = blob(100, 1)
        val (other, _) = blob(100, 2)
        cache.read(cached, cachedBytes)
        val readOnly = cache.readOnly()

        readOnly.open(REPO, cached).shouldNotBeNull().use { it.readAllBytes() } shouldBe cachedBytes
        readOnly.writer(REPO, other).shouldBeNull()
        readOnly.readOnly() shouldBe readOnly
        readOnly.toString() shouldContain "ReadOnly"
        readOnly.invalidate(REPO, cached)
        cache.lookup(cached).shouldBeNull()
    }

    @Test
    fun `an aborted write leaves nothing behind`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)

        val writer = cache.writer(REPO, descriptor).shouldNotBeNull()
        writer.write(bytes, 0, 50)
        writer.abort()

        cache.lookup(descriptor).shouldBeNull()
        temps() shouldBe emptyList()
    }

    @Test
    fun `a commit of fewer bytes than the descriptor's size is dropped`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)

        val writer = cache.writer(REPO, descriptor).shouldNotBeNull()
        writer.write(bytes, 0, 50)
        writer.commit()

        cache.lookup(descriptor).shouldBeNull()
        temps() shouldBe emptyList()
    }

    @Test
    fun `an invalidated blob is removed`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        cache.read(descriptor, bytes)

        cache.invalidate(REPO, descriptor)

        Files.exists(file(descriptor)).shouldBeFalse()
        cache.read(descriptor, bytes)
        downloads shouldBe 2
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
    fun `nothing is added with a limit of 0, nor a blob larger than the limit, of unknown size or another algorithm`() {
        val (descriptor, bytes) = blob(100)
        cache(maxBytes = 0).read(descriptor, bytes)
        cache(maxBytes = 0).lookup(descriptor).shouldBeNull()

        cache(maxBytes = 99).accepts(descriptor).shouldBeFalse()
        cache(maxBytes = 100).accepts(descriptor).shouldBeTrue()
        cache().writer(REPO, descriptor.copy(size = -1)).shouldBeNull()

        val sha512 = Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(bytes, Digest.Algorithm.SHA512), 100)
        cache().accepts(sha512).shouldBeFalse()
        cache().read(sha512, bytes) shouldBe bytes
        cache().lookup(sha512).shouldBeNull()
        cache().open(REPO, sha512).shouldBeNull()
        cache().invalidate(REPO, sha512)
    }

    @Test
    fun `a cached file of the wrong size is a miss and replaced by the next download, one of unknown size a hit`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        cache.read(descriptor, bytes)
        Files.write(file(descriptor), bytes.copyOf(50))

        cache.lookup(descriptor).shouldBeNull()
        cache.lookup(descriptor.copy(size = -1)).shouldNotBeNull()
        cache.read(descriptor, bytes) shouldBe bytes
        downloads shouldBe 2
        Files.readAllBytes(file(descriptor)) shouldBe bytes
    }

    @Test
    fun `an unwritable cache adds nothing`() {
        Files.writeString(dir.resolve("blobs"), "not a directory")
        val cache = cache()
        val (descriptor, bytes) = blob(100)

        cache.writer(REPO, descriptor).shouldBeNull()
        cache.read(descriptor, bytes) shouldBe bytes
        cache.stats() shouldBe CacheStats(0, 0)
        cache.evict(0) shouldBe PruneResult(0, 0, 0, 0)
    }

    @Test
    fun `a temporary file that disappears leaves the blob uncached`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        val writer = cache.writer(REPO, descriptor).shouldNotBeNull()
        writer.write(bytes, 0, bytes.size)
        temps().forEach(Files::delete)

        writer.commit()

        cache.lookup(descriptor).shouldBeNull()
    }

    @Test
    fun `the size is scanned once and kept as a running total, stale temporary files removed with the scan`() {
        val (existing, existingBytes) = blob(100, 1)
        cache().read(existing, existingBytes)
        val stale = dir.resolve("blobs/sha256/abc.tmp")
        Files.write(stale, ByteArray(10))
        Files.setLastModifiedTime(stale, FileTime.fromMillis(now - 2 * 60 * 60 * 1000))
        val cache = cache(maxBytes = 250)
        cache.knownSize shouldBe -1

        val (second, secondBytes) = blob(100, 2)
        cache.read(second, secondBytes)
        cache.knownSize shouldBe 200
        Files.exists(stale).shouldBeFalse()

        // a blob another process adds is not seen until the cache is over its limit and scans again
        val (foreign, foreignBytes) = blob(100, 3)
        Files.write(file(foreign), foreignBytes)
        cache.knownSize shouldBe 200
        cache.invalidate(REPO, second)
        cache.knownSize shouldBe 100

        val (fourth, fourthBytes) = blob(100, 4)
        now += 1000
        cache.read(fourth, fourthBytes)
        cache.knownSize shouldBe 200
        now += 1000
        val (fifth, fifthBytes) = blob(100, 5)
        cache.read(fifth, fifthBytes)
        withClue("over the limit: scanned, evicted, total corrected") { cache.knownSize shouldBe 200 }
        cache.stats() shouldBe CacheStats(2, 200)
        cache.lookup(fifth).shouldNotBeNull()
    }

    @Test
    fun `prune evicts down to the limit or everything, and stale temporary files`() {
        val cache = cache(maxBytes = 150)
        val blobs = (1..3).map { blob(100, it) }
        blobs.forEach { (descriptor, bytes) ->
            now += 1000
            // a limit as large as all of them while adding, so prune has something to do
            DiskBlobCache(dir.resolve("blobs")) { now }.read(descriptor, bytes)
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
    fun `prune keeps the newest blobs that fit instead of evicting the older ones behind a large recent one`() {
        val blobs = listOf(blob(30, 1), blob(30, 2), blob(30, 3), blob(120, 4))
        blobs.forEach { (descriptor, bytes) ->
            now += 1000
            DiskBlobCache(dir.resolve("blobs")) { now }.read(descriptor, bytes)
        }

        // the large blob used last does not fit the limit: it goes alone, the three small ones stay
        cache(maxBytes = 100).evict() shouldBe PruneResult(removed = 1, freed = 120, remaining = 3, remainingBytes = 90)
        blobs.take(3).forEach { (descriptor, _) -> cache().lookup(descriptor).shouldNotBeNull() }
    }

    @Test
    fun `a blob two writers add at once is cached once`() {
        val cache = cache()
        val (descriptor, bytes) = blob(1000)
        val one = cache.writer(REPO, descriptor).shouldNotBeNull()
        val two = cache.writer(REPO, descriptor).shouldNotBeNull()
        one.write(bytes, 0, bytes.size)
        two.write(bytes, 0, bytes.size)

        one.commit()
        two.commit()

        cache.stats() shouldBe CacheStats(1, 1000)
        temps() shouldBe emptyList()
    }

    @Test
    fun `a cached file that cannot be opened is a miss`() {
        val cache = cache()
        val (descriptor, bytes) = blob(100)
        cache.read(descriptor, bytes)
        val file = file(descriptor)
        file.toFile().setReadable(false).shouldBeTrue()
        try {
            if (Files.isReadable(file)) return // running as root: every file is readable
            cache.open(REPO, descriptor).shouldBeNull()
        } finally {
            file.toFile().setReadable(true)
        }
    }

    @Test
    fun `a registry blob closed just before its end is read to it and cached, one closed early is not`() {
        MiniRegistry().use { registry ->
            val repository = RepositoryRef(Registry(registry.authority), Repository("app"))
            val small = registry.putBlob("app", MediaTypes.OCI_LAYER_TAR_GZIP, Random(1).nextBytes(4096))
            val large = registry.putBlob("app", MediaTypes.OCI_LAYER_TAR_GZIP, Random(2).nextBytes(3 shl 20))
            val cache = cache()
            createClient(RegistryAccess(insecure = true, cache = cache), listOf(repository.registry)).use { client ->
                openRegistryBlob(client.blocking, repository, small, drain = true).use { it.readNBytes(4000) }
                openRegistryBlob(client.blocking, repository, large, drain = true).use { it.readNBytes(10) }
                cache.lookup(small).shouldNotBeNull()
                cache.lookup(large).shouldBeNull()

                val reads = registry.blobReads
                openRegistryBlob(client.blocking, repository, small, drain = true).use { input ->
                    input.shouldBeInstanceOf<RegistryBlobStream>()
                    input.markSupported().shouldBeFalse()
                    input.skip(0) shouldBe 0
                    input.skip(96) shouldBe 96
                    input.read() shouldBe (registry.blob("app", small.digest)!![96].toInt() and 0xFF)
                    input.cached.shouldBeTrue()
                    input.readAllBytes().size shouldBe 3999
                    input.skip(10) shouldBe 0
                }
                registry.blobReads shouldBe reads
            }
        }
    }

    @Test
    fun `without drain a registry blob closed early is not cached`() {
        MiniRegistry().use { registry ->
            val repository = RepositoryRef(Registry(registry.authority), Repository("app"))
            val small = registry.putBlob("app", MediaTypes.OCI_LAYER_TAR_GZIP, Random(1).nextBytes(4096))
            val cache = cache()
            createClient(RegistryAccess(insecure = true, cache = cache), listOf(repository.registry)).use { client ->
                openRegistryBlob(client.blocking, repository, small, drain = false).use { it.readNBytes(4000) }
            }
            cache.lookup(small).shouldBeNull()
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
        DiskBlobCache.defaultRoot(mapOf("XDG_CACHE_HOME" to "/x"), "/h") shouldBe Path.of("/x/kirc/blobs")
        DiskBlobCache.defaultRoot(mapOf("HOME" to "/home/u"), "/h", "Linux") shouldBe Path.of("/home/u/.cache/kirc/blobs")
        DiskBlobCache.defaultRoot(emptyMap(), "/h", "Linux") shouldBe Path.of("/h/.cache/kirc/blobs")
        DiskBlobCache.defaultRoot(emptyMap(), null, "Linux").shouldBeNull()

        DiskBlobCache.fromEnvironment(env = emptyMap(), userHome = null).shouldBeNull()
        DiskBlobCache.fromEnvironment(env = mapOf("HOME" to "/home/u"))!!.maxBytes shouldBe DEFAULT_CACHE_MAX_BYTES
        val limited = DiskBlobCache.fromEnvironment(dir, mapOf(CACHE_MAX_ENV to "500M"))!!
        limited.root shouldBe dir
        limited.maxBytes shouldBe (500L shl 20)
        shouldThrow<InvalidRequestException> { DiskBlobCache.fromEnvironment(dir, mapOf(CACHE_MAX_ENV to "lots")) }.message shouldContain
            "KIRC_CACHE_MAX=lots"
    }
}
