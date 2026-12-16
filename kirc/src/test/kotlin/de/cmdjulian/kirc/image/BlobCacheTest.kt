package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** A [BlobCache] in memory that records what the client asked of it. */
class MemoryBlobCache(private val writable: Boolean = true) : BlobCache {
    val entries: MutableMap<Digest, ByteArray> = ConcurrentHashMap()
    val opened: MutableList<Descriptor> = CopyOnWriteArrayList()
    val committed: MutableList<Digest> = CopyOnWriteArrayList()
    val aborted: MutableList<Digest> = CopyOnWriteArrayList()
    val invalidated: MutableList<Digest> = CopyOnWriteArrayList()

    /** The repositories of every call, in order. */
    val repositories: MutableList<RepositoryRef> = CopyOnWriteArrayList()

    /** The threads that aborted a write. */
    val abortThreads: MutableList<Thread> = CopyOnWriteArrayList()

    /** Counted down by every abort. */
    @Volatile
    var abortLatch: CountDownLatch = CountDownLatch(1)

    override fun open(repository: RepositoryRef, descriptor: Descriptor): InputStream? {
        repositories += repository
        opened += descriptor
        return entries[descriptor.digest]?.let(::ByteArrayInputStream)
    }

    override fun writer(repository: RepositoryRef, descriptor: Descriptor): BlobCache.Writer? {
        repositories += repository
        if (!writable) return null
        val buffer = ByteArrayOutputStream()
        return object : BlobCache.Writer {
            override fun write(bytes: ByteArray, offset: Int, length: Int) = buffer.write(bytes, offset, length)

            override fun commit() {
                entries[descriptor.digest] = buffer.toByteArray()
                committed += descriptor.digest
            }

            override fun abort() {
                aborted += descriptor.digest
                abortThreads += Thread.currentThread()
                abortLatch.countDown()
            }
        }
    }

    override fun invalidate(repository: RepositoryRef, descriptor: Descriptor) {
        repositories += repository
        invalidated += descriptor.digest
        entries.remove(descriptor.digest)
    }
}

/** A registry client's [BlobCache]: hits, downloads committed once verified, mismatches, partial reads, operations. */
@Timeout(60)
class BlobCacheTest {
    private val registry = FakeRegistry()
    private val cache = MemoryBlobCache()
    private val client: RegistryClient = registry.client { blobCache(cache) }
    private val toClose = CopyOnWriteArrayList<AutoCloseable>()

    /** The digests of the blob `GET`s the registry served. */
    private val downloads = CopyOnWriteArrayList<Digest>()

    private val amd64 = Platform("linux", "amd64")

    init {
        registry.blobGet = { _, digest, _ ->
            downloads += digest
            false
        }
    }

    @AfterEach
    fun close() {
        toClose.reversed().forEach { it.close() }
        client.close()
        registry.close()
    }

    private fun blob(content: ByteArray, repository: String = "app"): Digest {
        val digest = Digest.of(content)
        registry.blobs(repository)[digest] = content
        return digest
    }

    private fun events(): RecordedProgress {
        val events = CopyOnWriteArrayList<ProgressEvent>()
        return RecordedProgress({ events += it }, events)
    }

    @Test
    fun `a download is committed once verified and read from the cache afterwards`() {
        val content = Random.nextBytes(200_000)
        val digest = blob(content)

        client.blob(registry.repository("app"), digest).use { it.readAllBytes() } shouldBe content
        cache.committed.shouldContainExactly(digest)
        cache.entries[digest] shouldBe content

        client.blob(registry.repository("app"), digest).use { it.readAllBytes() } shouldBe content
        withClue("the second read came from the cache") { downloads.shouldContainExactly(digest) }
    }

    @Test
    fun `the cache gets the descriptor of the blob and the repository it is read from`() {
        val content = "config".encodeToByteArray()
        val descriptor = Descriptor(MediaTypes.OCI_CONFIG, blob(content), content.size.toLong())

        client.blob(registry.repository("app"), descriptor, ProgressListener.NONE).use { it.readAllBytes() } shouldBe content
        client.blob(registry.repository("app"), descriptor).use { it.readAllBytes() } shouldBe content

        cache.opened.shouldContainExactly(descriptor, descriptor)
        cache.repositories.toSet() shouldBe setOf(registry.repository("app"))
    }

    @Test
    fun `a closed client throws for a cached blob instead of reading it`() {
        val content = "cached".encodeToByteArray()
        val digest = blob(content)
        cache.entries[digest] = content
        val descriptor = Descriptor(MediaTypes.OCI_LAYER_TAR, digest, content.size.toLong())
        val stream = client.blob(registry.repository("app"), digest)

        client.close()

        shouldThrow<IllegalStateException> { client.blob(registry.repository("app"), digest) }.message shouldContain "closed"
        shouldThrow<IllegalStateException> { client.blob(registry.repository("app"), descriptor, ProgressListener.NONE) }
        shouldThrow<IllegalStateException> { client.blob(registry.repository("app"), digest) { it.readAllBytes() } }
        shouldThrow<IllegalStateException> { client.blobRange(registry.repository("app"), digest, 1) }
        shouldThrow<IllegalStateException> { client.blobRange(registry.repository("app"), descriptor, 1, 2) }
        withClue("a cached stream opened before stops as well") { shouldThrow<IllegalStateException> { stream.read() } }
        stream.close()
        downloads.shouldBeEmpty()
    }

    @Test
    fun `an interrupt stops a cached read with an InterruptedException`() {
        val content = Random.nextBytes(100_000)
        val digest = blob(content)
        cache.entries[digest] = content
        val range = client.blobRange(registry.repository("app"), digest, 10)

        client.blob(registry.repository("app"), digest).use { stream ->
            stream.readNBytes(10)
            Thread.currentThread().interrupt()
            shouldThrow<InterruptedException> { stream.readNBytes(10) }
        }
        Thread.currentThread().interrupt()
        shouldThrow<InterruptedException> { range.use { it.read() } }
        Thread.interrupted() shouldBe false
    }

    @Test
    fun `a download closed from another thread is aborted, never on the closing thread`() {
        val content = Random.nextBytes(300_000)
        val digest = blob(content)
        val stream = AtomicReference<InputStream>()
        val reader = Thread.ofVirtual().start {
            stream.set(client.blob(registry.repository("app"), digest).also { it.readNBytes(1000) })
        }
        reader.join()

        stream.get().close()

        cache.abortLatch.await(10, TimeUnit.SECONDS) shouldBe true
        cache.aborted.shouldContainExactly(digest)
        cache.abortThreads.single() shouldNotBe Thread.currentThread()
        cache.committed.shouldBeEmpty()
    }

    @Test
    fun `a download that does not match its digest is aborted, not committed`() {
        val content = "real".encodeToByteArray()
        val digest = blob(content)
        registry.blobGet = { _, _, exchange ->
            exchange.respond(200, "fake".encodeToByteArray())
            true
        }

        shouldThrow<DigestMismatchException> { client.blob(registry.repository("app"), digest).use { it.readAllBytes() } }

        cache.committed.shouldBeEmpty()
        cache.aborted.shouldContainExactly(digest)
        cache.entries.shouldBeEmpty()
    }

    @Test
    fun `a read closed before the end aborts the write`() {
        val content = Random.nextBytes(300_000)
        val digest = blob(content)

        client.blob(registry.repository("app"), digest).use { it.readNBytes(1000) }

        cache.committed.shouldBeEmpty()
        cache.aborted.shouldContainExactly(digest)
    }

    @Test
    fun `the reader overload verifies the rest and commits it`() {
        val content = Random.nextBytes(300_000)
        val digest = blob(content)

        client.blob(registry.repository("app"), digest) { it.readNBytes(10) }

        cache.committed.shouldContainExactly(digest)
    }

    @Test
    fun `a corrupt cached blob fails the read, is invalidated and downloaded the next time`() {
        val content = "real content".encodeToByteArray()
        val digest = blob(content)
        cache.entries[digest] = "rotten bytes".encodeToByteArray()

        val failure = shouldThrow<DigestMismatchException> { client.blob(registry.repository("app"), digest).use { it.readAllBytes() } }

        failure.message shouldContain digest.toString()
        cache.invalidated.shouldContainExactly(digest)
        downloads.shouldBeEmpty()
        client.blob(registry.repository("app"), digest).use { it.readAllBytes() } shouldBe content
        cache.entries[digest] shouldBe content
    }

    @Test
    fun `a corrupt cached config is downloaded again while resolving a platform`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image)
        val config = image.config()
        cache.entries[config] = "rotten".encodeToByteArray()

        client.images().config(registry.reference("app"), amd64).digest shouldBe config

        cache.invalidated.shouldContainExactly(config)
        downloads.shouldContainExactly(config)
        cache.entries[config] shouldBe image.blobs.getValue(config)
    }

    @Test
    fun `a cached blob of the wrong size is invalidated`() {
        val content = "content".encodeToByteArray()
        val digest = blob(content)
        cache.entries[digest] = content + "more".encodeToByteArray()
        val descriptor = Descriptor(MediaTypes.OCI_LAYER_TAR, digest, content.size.toLong())

        shouldThrow<DigestMismatchException> {
            client.blob(registry.repository("app"), descriptor, ProgressListener.NONE).use { it.readAllBytes() }
        }

        cache.invalidated.shouldContainExactly(digest)
    }

    @Test
    fun `a read-only cache is read but not written`() {
        val cached = "cached".encodeToByteArray()
        val other = "other".encodeToByteArray()
        val readOnly = MemoryBlobCache(writable = false).also { it.entries[Digest.of(cached)] = cached }
        registry.client { blobCache(readOnly) }.use { client ->
            client.blob(registry.repository("app"), blob(cached)).use { it.readAllBytes() } shouldBe cached
            client.blob(registry.repository("app"), blob(other)).use { it.readAllBytes() } shouldBe other
        }

        downloads.shouldContainExactly(Digest.of(other))
        readOnly.entries.shouldNotContainKey(Digest.of(other))
    }

    @Test
    fun `a cache that throws is a miss and does not fail the read`() {
        val content = "content".encodeToByteArray()
        val digest = blob(content)
        val broken = object : BlobCache {
            override fun open(repository: RepositoryRef, descriptor: Descriptor): InputStream = throw IOException("disk gone")

            override fun writer(repository: RepositoryRef, descriptor: Descriptor): BlobCache.Writer = object : BlobCache.Writer {
                override fun write(bytes: ByteArray, offset: Int, length: Int) = throw IOException("disk full")

                override fun commit() = error("never committed")

                override fun abort() = error("abort must not throw")
            }

            override fun invalidate(repository: RepositoryRef, descriptor: Descriptor) = error("never invalidated")
        }

        registry.client { blobCache(broken) }.use { client ->
            client.blob(registry.repository("app"), digest).use { it.readAllBytes() } shouldBe content
        }
    }

    @Test
    fun `a failing commit leaves the read intact`() {
        val content = "content".encodeToByteArray()
        val digest = blob(content)
        val failing = object : BlobCache {
            override fun open(repository: RepositoryRef, descriptor: Descriptor): InputStream? = null

            override fun writer(repository: RepositoryRef, descriptor: Descriptor): BlobCache.Writer = object : BlobCache.Writer {
                override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit

                override fun commit() = throw IOException("cannot move")

                override fun abort() = Unit
            }

            override fun invalidate(repository: RepositoryRef, descriptor: Descriptor) = Unit
        }

        registry.client { blobCache(failing) }.use { client ->
            client.blob(registry.repository("app"), digest).use { it.readAllBytes() } shouldBe content
        }
    }

    @Test
    fun `ranges of a cached blob are read from the cache`() {
        val content = Random.nextBytes(10_000)
        val digest = blob(content)
        cache.entries[digest] = content

        client.blobRange(registry.repository("app"), digest, 100, 50).use { it.readAllBytes() } shouldBe content.copyOfRange(100, 150)
        client.blobRange(registry.repository("app"), digest, 9_990).use { it.readAllBytes() } shouldBe content.copyOfRange(9_990, 10_000)

        downloads.shouldBeEmpty()
    }

    @Test
    fun `a range of a known size tells the cache the size`() {
        val content = Random.nextBytes(1000)
        val descriptor = Descriptor(MediaTypes.OCI_LAYER_TAR, blob(content), content.size.toLong())
        cache.entries[descriptor.digest] = content

        client.blobRange(registry.repository("app"), descriptor, 10, 5).use { it.readAllBytes() } shouldBe content.copyOfRange(10, 15)

        cache.opened.shouldContainExactly(descriptor)
    }

    @Test
    fun `a range beyond a short cached entry is read from the registry`() {
        val content = Random.nextBytes(1000)
        val digest = blob(content)
        cache.entries[digest] = content.copyOf(10)

        client.blobRange(registry.repository("app"), digest, 500, 10).use { it.readAllBytes() } shouldBe content.copyOfRange(500, 510)

        downloads.shouldContainExactly(digest)
    }

    @Test
    fun `the listener overload reports a download and a cached read`() {
        val content = Random.nextBytes(2 * ProgressEvent.PROGRESS_STEP.toInt())
        val descriptor = Descriptor(MediaTypes.OCI_LAYER_TAR, blob(content), content.size.toLong())
        (val listener, val events) = events()

        client.blob(registry.repository("app"), descriptor, listener).use { it.readAllBytes() } shouldBe content
        val downloaded = events.toList()
        events.clear()
        client.blob(registry.repository("app"), descriptor, listener).use { it.readAllBytes() } shouldBe content

        downloaded.first().kind shouldBe ProgressEvent.Kind.STARTED
        downloaded.last().kind shouldBe ProgressEvent.Kind.COMPLETED
        downloaded.map { it.isCached }.toSet() shouldBe setOf(false)
        events.first().kind shouldBe ProgressEvent.Kind.STARTED
        events.last().kind shouldBe ProgressEvent.Kind.COMPLETED
        events.last().toString() shouldContain "cached"
        events.map { it.isCached }.toSet() shouldBe setOf(true)
        events.count { it.kind == ProgressEvent.Kind.COMPLETED } shouldBe 1
    }

    @Test
    fun `the listener overload reports no completion for a read closed early`() {
        val content = Random.nextBytes(100_000)
        val descriptor = Descriptor(MediaTypes.OCI_LAYER_TAR, blob(content), content.size.toLong())
        (val listener, val events) = events()

        client.blob(registry.repository("app"), descriptor, listener).use { it.readNBytes(10) }

        events.map { it.kind }.shouldNotContain(ProgressEvent.Kind.COMPLETED)
    }

    @Test
    fun `a pull reads the blobs of a second pull from the cache and reports them as cached`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a"), ImageBuilder.layer("b")))
        registry.put("app", image)
        val first = events()
        val second = events()
        val firstEvents = first.events
        val secondEvents = second.events

        client.images().pull(registry.reference("app"), dir.resolve("one"), TransferOption.progress(first.listener))
        val afterFirst = downloads.toList()
        client.images().pull(registry.reference("app"), dir.resolve("two"), TransferOption.progress(second.listener))

        afterFirst.toSet() shouldBe image.blobs.keys
        withClue("nothing downloaded the second time") { downloads.toList() shouldBe afterFirst }
        cache.entries.keys shouldBe image.blobs.keys
        firstEvents.filter { it.isCached }.shouldBeEmpty()
        val layers = image.blobs.keys - image.config()
        secondEvents.filter { it.kind == ProgressEvent.Kind.COMPLETED && it.isCached }.map { it.descriptor.digest }
            .shouldContainAll(layers)
        Files.readAllBytes(dir.resolve("two/blobs/sha256/${layers.first().hex}")) shouldBe image.blobs.getValue(layers.first())
    }

    @Test
    fun `resolving a platform caches the config`() {
        val image = ImageBuilder.multiPlatform(attestations = false)
        registry.put("app", image)

        val config = client.images().config(registry.reference("app"), amd64)
        client.images().config(registry.reference("app"), amd64).rawBytes shouldBe config.rawBytes

        cache.entries.shouldContainKey(config.digest)
        downloads.count { it == config.digest } shouldBe 1
    }

    @Test
    fun `an export reads cached blobs`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image)
        image.blobs.forEach { [digest, bytes] -> cache.entries[digest] = bytes }

        client.images().export(registry.reference("app"), OutputStream.nullOutputStream(), TransferOption.parallelism(1))

        withClue("the config is read while resolving, the layer from the cache") { downloads.shouldBeEmpty() }
    }

    @Test
    fun `a registry copy reads cached blobs and adds downloaded ones, referrers included`() {
        FakeRegistry().use { other ->
            registry.referrersApi = true
            val image = ImageBuilder.image(amd64)
            val signature = ImageBuilder.artifact(image.root, "application/vnd.example.signature")
            registry.put("app", image)
            registry.put("app", signature, null)
            val both = registry.client(other) { blobCache(cache) }.also { toClose += it }
            (val listener, val events) = events()

            both.images().copy(registry.reference("app"), other.reference("dst"), CopyOption.INCLUDE_REFERRERS)
            cache.entries.keys shouldContainAll signature.blobs.keys
            cache.entries.keys shouldContainAll image.blobs.keys
            val afterFirst = downloads.toList()

            both.images().copy(
                registry.reference("app"),
                other.reference("again"),
                CopyOption.INCLUDE_REFERRERS,
                TransferOption.progress(listener),
            )

            withClue("the second copy read every blob from the cache") { downloads.toList() shouldBe afterFirst }
            other.manifest("again", signature.digest.toString())!!.bytes shouldBe signature.manifestBytes()
            events.filter { it.kind == ProgressEvent.Kind.COMPLETED && it.isCached }.map { it.descriptor.digest }
                .shouldContain(image.blobs.keys.first { it != image.config() })
        }
    }

    @Test
    fun `a push from a source does not consult the cache`() {
        val image = ImageBuilder.image(amd64)

        client.images().push(registry.reference("app"), image.source())

        cache.opened.shouldBeEmpty()
        registry.blobs("app").keys shouldContainExactlyInAnyOrder image.blobs.keys
    }

    /** The digest of the config of this single-platform image. */
    private fun TestImage.config(): Digest = ImageManifest.parse(manifestBytes()).config.digest
}
