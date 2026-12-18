package de.cmdjulian.kirc.image

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldBeSorted
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeBetween
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeZero
import io.kotest.matchers.longs.shouldBeZero
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.maps.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** Pull, push and copy against [FakeRegistry]s: platforms, progress, mounts, referrers, failures and interrupts. */
@Timeout(60)
class TransferTest {
    private val registry = FakeRegistry()
    private val client: RegistryClient = registry.client()
    private val images = client.images()
    private val toClose = CopyOnWriteArrayList<AutoCloseable>()

    @AfterEach
    fun close() {
        toClose.reversed().forEach { it.close() }
        client.close()
        registry.close()
        withClue("transfer threads left") { Transfers.alive.get().shouldBeZero() }
    }

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val armV7 = Platform("linux", "arm", "v7")

    private fun events(): RecordedProgress {
        val events = CopyOnWriteArrayList<ProgressEvent>()
        return RecordedProgress({ events += it }, events)
    }

    private fun blobFile(layout: Path, digest: Digest): Path = layout.resolve("blobs/sha256/${digest.hex}")

    private fun layoutIndex(layout: Path): ImageIndex = ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json")))

    // -------------------------------------------------------------------------------------------------------- pull

    @Test
    fun `pull of all platforms writes an OCI layout with the original index`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")
        (val listener, val events) = events()

        val result = images.pull(registry.reference("app:v1"), dir, PlatformFilter.all(), TransferOption.progress(listener))

        result.digest shouldBe image.digest
        result.manifests.map { it.digest }.shouldHaveSize(7).last() shouldBe image.digest
        result.blobs.map { it.digest } shouldContainExactlyInAnyOrder image.blobs.keys
        result.transferredBytes shouldBe image.blobs.values.sumOf { it.size.toLong() }
        Files.readString(dir.resolve("oci-layout")) shouldBe """{"imageLayoutVersion":"1.0.0"}"""
        (image.blobs + image.manifests.mapValues { it.value.bytes }).forEach { [digest, bytes] ->
            withClue("$digest") { Files.readAllBytes(blobFile(dir, digest)) shouldBe bytes }
        }
        (val entryDigest = digest, val mediaType, val annotations) = layoutIndex(dir).manifests.single()
        entryDigest shouldBe image.digest
        mediaType shouldBe MediaTypes.OCI_INDEX
        annotations.shouldContain(Annotations.REF_NAME, "v1").shouldContain(
            Annotations.CONTAINERD_IMAGE_NAME,
            "${registry.registry}/app:v1",
        )
        Files.walk(dir).use { files -> files.filter { it.fileName.toString().endsWith(".part") }.toList().shouldBeEmpty() }

        // every blob: QUEUED, STARTED, PROGRESS…, COMPLETED with all bytes
        val byBlob = events.groupBy { it.descriptor.digest }
        byBlob.keys shouldContainExactlyInAnyOrder image.blobs.keys
        byBlob.forEach { [digest, blobEvents] ->
            blobEvents.first().kind shouldBe ProgressEvent.Kind.QUEUED
            blobEvents.last().kind shouldBe ProgressEvent.Kind.COMPLETED
            blobEvents.last().bytes shouldBe image.blobs.getValue(digest).size.toLong()
            blobEvents.last { it.kind == ProgressEvent.Kind.PROGRESS }.bytes shouldBe blobEvents.last().total
        }

        // again: everything exists, nothing is downloaded
        events.clear()
        val again = images.pull(registry.reference("app:v1"), dir, PlatformFilter.all(), TransferOption.progress(listener))
        again.transferredBytes.shouldBeZero()
        events.map { it.kind }.toSet().shouldContainExactly(ProgressEvent.Kind.QUEUED, ProgressEvent.Kind.EXISTED)
        layoutIndex(dir).manifests shouldHaveSize 1
    }

    @Test
    fun `pull of one platform stores its manifest as the image`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image)

        val result = images.pull(registry.reference("app"), dir, PlatformFilter.single(armV7))

        val resolved = images.resolve(registry.reference("app"), armV7)
        result.digest shouldBe resolved.manifestDigest
        result.root.platform shouldBe armV7
        result.manifests shouldHaveSize 1
        result.blobs.map { it.digest } shouldContainExactlyInAnyOrder
            resolved.imageManifest.layers.map { it.digest } + resolved.config.digest
        (val digest, val platform) = layoutIndex(dir).manifests.single()
        digest shouldBe resolved.manifestDigest
        platform shouldBe armV7
        Files.exists(blobFile(dir, image.digest)).shouldBeFalse()

        // a second image is added to the layout, the same name replaces its entry
        registry.put("other", ImageBuilder.image(amd64))
        images.pull(registry.reference("other"), dir, PlatformFilter.all())
        images.pull(registry.reference("app"), dir, PlatformFilter.single(arm64))
        layoutIndex(dir).manifests.map {
            it.annotations[Annotations.CONTAINERD_IMAGE_NAME]
        }.shouldContainExactly("${registry.registry}/other:latest", "${registry.registry}/app:latest")
        layoutIndex(dir).manifests.last().platform shouldBe arm64
    }

    @Test
    fun `pull of a platform subset builds a new index with their attestations`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image)

        val result = images.pull(registry.reference("app"), dir, PlatformFilter.matching(amd64, arm64))

        result.digest shouldNotBe image.digest
        (val mediaType, val manifests) = ImageIndex.parse(Files.readAllBytes(blobFile(dir, result.digest)))
        mediaType shouldBe MediaTypes.OCI_INDEX
        val original = ImageIndex.parse(image.manifestBytes()).manifests
        val kept = original.filter { it.platform == amd64 || it.platform == arm64 }
        val keptAttestations =
            original.filter { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] in kept.map { k -> k.digest.toString() } }
        manifests shouldContainExactly kept + keptAttestations
        Digest.of(Files.readAllBytes(blobFile(dir, result.digest))) shouldBe result.digest

        // all platforms matching keeps the original index
        val all = images.pull(registry.reference("app"), dir, PlatformFilter.matching(amd64, arm64, armV7))
        all.digest shouldBe image.digest
        shouldThrow<PlatformNotFoundException> {
            images.pull(registry.reference("app"), dir, PlatformFilter.matching(Platform("windows", "amd64")))
        }
    }

    @Test
    fun `concurrent pulls into one layout keep every index entry`(@TempDir dir: Path) {
        val names = (1..8).map { "app$it" }
        names.forEach { registry.put(it, ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer(it)))) }
        val failures = CopyOnWriteArrayList<Throwable>()

        names.map { name ->
            Thread.ofVirtual().start {
                try {
                    images.pull(registry.reference(name), dir)
                } catch (e: Throwable) {
                    failures += e
                }
            }
        }.forEach { it.join() }

        failures.shouldBeEmpty()
        layoutIndex(dir).manifests.map { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] } shouldContainExactlyInAnyOrder
            names.map { "${registry.registry}/$it:latest" }
    }

    @Test
    fun `a pull of a missing reference creates no layout`(@TempDir dir: Path) {
        shouldThrow<NotFoundException> { images.pull(registry.reference("missing"), dir.resolve("layout")) }
        Files.exists(dir.resolve("layout")).shouldBeFalse()
    }

    @Test
    fun `pull into a callback sink`() {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a"), ImageBuilder.layer("b")), docker = true)
        registry.put("app", image)
        val received = ConcurrentHashMap<Digest, ByteArray>()
        val finished = AtomicReference<Descriptor>()
        val sink = object : ImageSink {
            override fun contains(descriptor: Descriptor) = false

            override fun writeBlob(descriptor: Descriptor, content: InputStream) {
                received[descriptor.digest] = content.readAllBytes()
            }

            override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) {
                received[descriptor.digest] = bytes
            }

            override fun finish(reference: ImageReference, root: Descriptor) = finished.set(root)
        }

        images.pull(registry.reference("app"), sink)

        received.keys shouldContainExactlyInAnyOrder image.blobs.keys + image.digest
        finished.get().mediaType shouldBe MediaTypes.DOCKER_MANIFEST
        finished.get().digest shouldBe image.digest
    }

    @Test
    fun `a default pull and export of an artifact with a config that is no image config work`(@TempDir dir: Path) {
        // like `oras push reg/repo:cfg --config settings.yaml:application/vnd.example.config.v1+yaml file.txt`
        val config = "key: value\n".encodeToByteArray()
        val payload = "file content".encodeToByteArray()
        val configDescriptor = Descriptor("application/vnd.example.config.v1+yaml", Digest.of(config), config.size.toLong())
        val layer = Descriptor("application/octet-stream", Digest.of(payload), payload.size.toLong())
        val manifest = ImageManifest(mediaType = MediaTypes.OCI_MANIFEST, config = configDescriptor, layers = listOf(layer)).encode()
        val root = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifest), manifest.size.toLong())
        val artifact = TestImage(
            root,
            mapOf(root.digest to StoredManifest(MediaTypes.OCI_MANIFEST, manifest)),
            mapOf(configDescriptor.digest to config, layer.digest to payload),
        )
        registry.put("cfg", artifact)

        images.pull(registry.reference("cfg"), dir.resolve("layout")).digest shouldBe root.digest
        Files.readAllBytes(blobFile(dir.resolve("layout"), configDescriptor.digest)) shouldBe config
        images.export(registry.reference("cfg"), dir.resolve("a.tar")).digest shouldBe root.digest
        // a strict filter still checks: an artifact has no platform to match
        images.pull(registry.reference("cfg"), dir.resolve("strict"), PlatformFilter.single(amd64)).digest shouldBe root.digest
    }

    @Test
    fun `host picks the platform of that machine from an index and accepts a single manifest of any platform`(@TempDir dir: Path) {
        val armHost = PlatformFilter.host(arm64)
        armHost.toString() shouldBe "PlatformFilter(single linux/arm64)"
        val index = ImageBuilder.multiPlatform(attestations = false)
        registry.put("multi", index, "v1")
        val picked = images.pull(registry.reference("multi:v1"), dir.resolve("multi"), armHost)
        picked.manifests shouldHaveSize 1
        picked.digest shouldBe images.resolve(registry.reference("multi:v1"), arm64).manifestDigest

        // like current(), unlike single(): a single-manifest image is taken whatever its platform
        val amd64Only = ImageBuilder.image(amd64)
        registry.put("amd64-only", amd64Only, "v1")
        images.pull(registry.reference("amd64-only:v1"), dir.resolve("lenient"), armHost).digest shouldBe amd64Only.digest
        shouldThrow<PlatformNotFoundException> {
            images.pull(registry.reference("amd64-only:v1"), dir.resolve("strict"), PlatformFilter.single(arm64))
        }

        // no image for that machine in an index is an error naming it
        shouldThrow<PlatformNotFoundException> {
            images.pull(registry.reference("multi:v1"), dir.resolve("s390x"), PlatformFilter.host(Platform("linux", "s390x")))
        }.message shouldContain "linux/s390x"
    }

    @Test
    fun `a corrupt blob fails the pull and leaves nothing behind`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a")))
        registry.put("app", image)
        val layer = manifestOf(image).layers.single().digest
        registry.blobs("app")[layer] = Random.nextBytes(image.blobs.getValue(layer).size)

        shouldThrow<DigestMismatchException> { images.pull(registry.reference("app"), dir) }

        Files.exists(blobFile(dir, layer)).shouldBeFalse()
        Files.exists(dir.resolve("index.json")).shouldBeFalse()
        Files.walk(dir).use { files -> files.filter { it.fileName.toString().endsWith(".part") }.toList().shouldBeEmpty() }
    }

    @Test
    fun `a broken download is resumed with Range`(@TempDir dir: Path) {
        val random = Random.nextBytes(3 * 1024 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(random, Digest.of(random), MediaTypes.OCI_LAYER_TAR)))
        registry.put("app", image)
        val broken = AtomicBoolean()
        registry.blobGet = { _, digest, exchange ->
            if (digest == Digest.of(random) && broken.compareAndSet(false, true)) {
                exchange.sendResponseHeaders(200, random.size.toLong())
                exchange.responseBody.write(random, 0, random.size / 2)
                exchange.responseBody.flush()
                // the connection breaks
                exchange.close()
                true
            } else {
                false
            }
        }

        registry.client { maxAttempts(3) }.use { it.images().pull(registry.reference("app"), dir) }

        Files.readAllBytes(blobFile(dir, Digest.of(random))) shouldBe random
        registry.server.requests.filter { it.path.endsWith(Digest.of(random).toString()) }.mapNotNull { it.headers["Range"] } shouldHaveSize
            1
    }

    @Test
    fun `chunked push reports progress across chunks`(@TempDir dir: Path) {
        val random = Random.nextBytes(3 * 1024 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(random, Digest.of(random), MediaTypes.OCI_LAYER_TAR)))
        (val listener, val events) = events()

        registry.client { chunkSize(1024L * 1024) }.use {
            it.images().push(registry.reference("chunked:v1"), image.writeLayout(dir), TransferOption.progress(listener))
        }

        registry.blob("chunked", Digest.of(random)) shouldBe random
        val layerEvents = events.filter { it.descriptor.digest == Digest.of(random) }
        layerEvents.first().kind shouldBe ProgressEvent.Kind.QUEUED
        layerEvents.last().kind shouldBe ProgressEvent.Kind.COMPLETED
        val progress = layerEvents.filter { it.kind == ProgressEvent.Kind.PROGRESS }.map { it.bytes }
        progress.shouldBeSorted().shouldHaveAtLeastSize(4).last() shouldBe random.size.toLong()
        registry.server.requests.count { it.method == "PATCH" } shouldBe 3
    }

    @Test
    fun `a chunked copy requests every source chunk once with Range`() {
        FakeRegistry().use { other ->
            val random = Random.nextBytes(3 * 1024 * 1024 + 17)
            val layer = Digest.of(random)
            val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(random, layer, MediaTypes.OCI_LAYER_TAR)))
            registry.put("src", image, "v1")
            (val listener, val events) = events()

            registry.client(other) { chunkSize(1024L * 1024) }.use {
                it.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), TransferOption.progress(listener))
            }

            other.blob("dst", layer) shouldBe random
            // one GET per chunk, each for exactly the bytes of the chunk, not the blob again from its start
            val gets = registry.server.requests.filter { it.method == "GET" && it.path.endsWith(layer.toString()) }
            gets.map {
                it.headers["Range"]
            }.shouldContainExactly("bytes=0-1048575", "bytes=1048576-2097151", "bytes=2097152-3145727", "bytes=3145728-3145744")
            other.server.requests.count { it.method == "PATCH" } shouldBe 4
            val progress = events.filter { it.descriptor.digest == layer && it.kind == ProgressEvent.Kind.PROGRESS }.map { it.bytes }
            progress.shouldBeSorted().last() shouldBe random.size.toLong()
        }
    }

    @Test
    fun `a refused mount falls back to an upload`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a"), ImageBuilder.layer("b")))
        registry.put("src", image, "v1")
        registry.mountDenied += listOf("pushed", "copied")
        (val listener, val events) = events()
        val finals = setOf(ProgressEvent.Kind.COMPLETED, ProgressEvent.Kind.EXISTED, ProgressEvent.Kind.MOUNTED)

        images.push(
            registry.reference("pushed:v1"),
            image.writeLayout(dir),
            PushOption.mountFrom(registry.repository("src")),
            TransferOption.progress(listener),
        )

        events.filter { it.kind in finals }.map { it.kind }.shouldHaveSize(image.blobs.size).shouldContainOnly(ProgressEvent.Kind.COMPLETED)
        image.blobs.forEach { [digest, bytes] -> registry.blob("pushed", digest) shouldBe bytes }

        events.clear()
        images.copy(registry.reference("src:v1"), registry.reference("copied:v1"), TransferOption.progress(listener))

        events.filter { it.kind in finals }.map { it.kind }.shouldHaveSize(image.blobs.size).shouldContainOnly(ProgressEvent.Kind.COMPLETED)
        image.blobs.forEach { [digest, bytes] -> registry.blob("copied", digest) shouldBe bytes }
        registry.manifest("copied", "v1")!!.bytes shouldBe image.manifestBytes()
        val mounts =
            registry.server.requests.filter { it.method == "POST" && "/copied/" in it.path && "mount=" in it.uri.rawQuery.orEmpty() }
        mounts shouldHaveSize image.blobs.size
    }

    @Test
    fun `a source blob that does not match its digest fails the push`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val layout = image.writeLayout(dir)
        val layer = manifestOf(image).layers.single().digest
        val file = blobFile(layout, layer)
        Files.write(file, Files.readAllBytes(file).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })

        shouldThrow<DigestMismatchException> { images.push(registry.reference("bad:v1"), layout) }
        registry.blob("bad", layer).shouldBeNull()
        registry.manifest("bad", "v1").shouldBeNull()
    }

    @Test
    fun `downloads run in parallel up to the limit`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..8).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        registry.blobGet = { _, _, _ ->
            Thread.sleep(100)
            false
        }

        images.pull(registry.reference("app"), dir, TransferOption.parallelism(2))
        registry.maxBlobGetsInFlight.get() shouldBe 2

        registry.maxBlobGetsInFlight.set(0)
        images.pull(registry.reference("app"), dir.resolve("default"))
        registry.maxBlobGetsInFlight.get() shouldBe 3
    }

    @Test
    fun `the first failure cancels the other downloads`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..5).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        val layers = manifestOf(image).layers.map { it.digest }
        val broken = layers.first()
        val aborted = CountDownLatch(layers.size - 1)
        val reached = AtomicInteger()
        registry.blobGet = { _, digest, exchange ->
            when (digest) {
                !in layers -> false

                broken -> {
                    // fails only once every layer download reached the server, so each of the others must be aborted (a
                    // fixed sleep let a download start after the failure on a slow runner, which then never counted down)
                    reached.incrementAndGet()
                    waitUntil { reached.get() == layers.size }
                    exchange.respond(500, "broken")
                    true
                }

                else -> {
                    reached.incrementAndGet()
                    hang(exchange, aborted)
                    true
                }
            }
        }
        val started = System.nanoTime()

        shouldThrow<UnexpectedStatusException> { images.pull(registry.reference("app"), dir, TransferOption.parallelism(10)) }

        TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) shouldBeLessThan 10
        Transfers.alive.get().shouldBeZero()
        withClue("the server saw the other downloads aborted") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        Files.walk(dir).use { files -> files.filter { it.fileName.toString().endsWith(".part") }.toList().shouldBeEmpty() }
    }

    @Test
    fun `interrupting a pull stops all transfers`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..4).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        val layers = manifestOf(image).layers.map { it.digest }
        val aborted = CountDownLatch(layers.size)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layers) hang(exchange, aborted)
            digest in layers
        }
        val baseline = TestThreads.platformThreads()
        (val listener, val events) = events()
        val failure = AtomicReference<Throwable>()
        registry.client().use { own ->
            val caller = Thread.ofVirtual().start {
                try {
                    own.images().pull(registry.reference("app"), dir, TransferOption.parallelism(10), TransferOption.progress(listener))
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            waitUntil { events.count { it.kind == ProgressEvent.Kind.STARTED } == image.blobs.size }
            withClue("the client's selector threads") { (TestThreads.kircPlatformThreads() - baseline).shouldNotBeEmpty() }

            caller.interrupt()

            caller.join(Duration.ofSeconds(10)).shouldBeTrue()
        }
        failure.get().shouldBeInstanceOf<InterruptedException>()
        Transfers.alive.get().shouldBeZero()
        withClue("the server saw every download aborted") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        Files.walk(dir).use { files -> files.filter { it.fileName.toString().endsWith(".part") }.toList().shouldBeEmpty() }
        TestThreads.awaitEnded(baseline)
    }

    // -------------------------------------------------------------------------------------------------------- push

    @Test
    fun `push of an OCI layout is byte-exact, then exists, then mounts`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform(docker = true)
        val layout = image.writeLayout(dir.resolve("layout"), "v1")
        (val listener, val events) = events()

        val result = images.push(registry.reference("pushed:v1"), layout, TransferOption.progress(listener))

        result.digest shouldBe image.digest
        registry.manifest("pushed", "v1").shouldNotBeNull()
        registry.manifest("pushed", "v1")!!.bytes shouldBe image.manifestBytes()
        registry.manifest("pushed", "v1")!!.mediaType shouldBe MediaTypes.DOCKER_MANIFEST_LIST
        image.manifests.forEach { [digest, manifest] -> registry.manifest("pushed", digest.toString())!!.bytes shouldBe manifest.bytes }
        image.blobs.forEach { [digest, bytes] -> registry.blob("pushed", digest) shouldBe bytes }
        events.filter { it.kind == ProgressEvent.Kind.COMPLETED }.map { it.descriptor.digest } shouldContainExactlyInAnyOrder
            image.blobs.keys
        result.transferredBytes shouldBe image.blobs.values.sumOf { it.size.toLong() }
        // manifests children first, the index by tag last
        val manifestPuts =
            registry.server.requests.filter { it.method == "PUT" && "/manifests/" in it.path }.map { it.path.substringAfterLast('/') }
        manifestPuts.last() shouldBe "v1"
        manifestPuts.dropLast(1) shouldContainExactlyInAnyOrder image.manifests.keys.filter { it != image.digest }.map { it.toString() }

        events.clear()
        images.push(registry.reference("pushed:v2"), ImageSource.ociLayout(layout, "v1"), TransferOption.progress(listener))
        events.map { it.kind }.toSet().shouldContainExactly(ProgressEvent.Kind.QUEUED, ProgressEvent.Kind.EXISTED)

        events.clear()
        val mounted = images.push(
            registry.reference("mounted:v1"),
            layout,
            TransferOption.progress(listener),
            PushOption.mountFrom(registry.repository("pushed")),
        )
        events.map { it.kind }.toSet().shouldContainExactly(ProgressEvent.Kind.QUEUED, ProgressEvent.Kind.MOUNTED)
        mounted.transferredBytes.shouldBeZero()
        registry.manifest("mounted", "v1")!!.bytes shouldBe image.manifestBytes()
    }

    @Test
    fun `push of a single platform of a layout`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        val layout = image.writeLayout(dir)

        val result = images.push(registry.reference("single:v1"), ImageSource.ociLayout(layout), PlatformFilter.single(arm64))

        result.root.platform shouldBe arm64
        Digest.of(registry.manifest("single", "v1")!!.bytes) shouldBe result.digest
        registry.blobs("single") shouldHaveSize 3
    }

    @Test
    fun `layouts with several images need a name`(@TempDir dir: Path) {
        val layout = ImageBuilder.image(amd64).writeLayout(dir)
        val index = ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json")))
        val otherName = index.manifests.single().copy(annotations = mapOf(Annotations.REF_NAME to "other"))
        Files.write(layout.resolve("index.json"), index.copy(manifests = index.manifests + otherName).encode())

        shouldThrow<IllegalArgumentException> { images.push(registry.reference("x:v1"), layout) }.message shouldContain "latest, other"
        shouldThrow<IllegalArgumentException> { images.push(registry.reference("x:v1"), ImageSource.ociLayout(layout, "missing")) }
        images.push(registry.reference("x:v1"), ImageSource.ociLayout(layout, "other")).root.digest shouldBe index.manifests.single().digest
        shouldThrow<CorruptArchiveException> { images.push(registry.reference("x:v1"), dir.resolve("nothing")) }
    }

    @Test
    fun `interrupting a push stops all uploads`(@TempDir dir: Path) {
        val layers = (1..3).map { Random.nextBytes(8 * 1024 * 1024).let { r -> TestLayer(r, Digest.of(r), MediaTypes.OCI_LAYER_TAR) } }
        val layout = ImageBuilder.image(amd64, layers = layers).writeLayout(dir)
        val uploads = SlowUploads()
        registry.upload = { _, exchange ->
            if (exchange.requestMethod == "PATCH") uploads.read(exchange)
            exchange.requestMethod == "PATCH"
        }

        interrupted(layers.map { Digest.of(it.bytes) }) { own, listener ->
            own.images().push(registry.reference("app:v1"), layout, TransferOption.parallelism(10), TransferOption.progress(listener))
        }

        // what the socket buffers held is still read, but no upload is sent completely
        waitUntil { uploads.active.get() == 0 }
        withClue("uploads received completely") { uploads.completed.get().shouldBeZero() }
        registry.manifest("app", "v1").shouldBeNull()
    }

    @Test
    fun `interrupting a copy stops all downloads and uploads`() {
        FakeRegistry().use { other ->
            val layers = (1..3).map { Random.nextBytes(3 * 1024 * 1024).let { r -> TestLayer(r, Digest.of(r), MediaTypes.OCI_LAYER_TAR) } }
            registry.put("src", ImageBuilder.image(amd64, layers = layers), "v1")
            val digests = layers.map { Digest.of(it.bytes) }
            val downloadsEnded = CountDownLatch(layers.size)
            registry.blobGet = { _, digest, exchange ->
                if (digest in digests) dribble(exchange, layers.first().bytes.size.toLong(), downloadsEnded)
                digest in digests
            }
            val uploads = SlowUploads()
            other.upload = { _, exchange ->
                if (exchange.requestMethod == "PATCH") uploads.read(exchange)
                exchange.requestMethod == "PATCH"
            }

            interrupted(digests, other) { own, listener ->
                own.images().copy(
                    registry.reference("src:v1"),
                    other.reference("dst:v1"),
                    TransferOption.parallelism(10),
                    TransferOption.progress(listener),
                )
            }

            withClue("the source saw every download aborted") { downloadsEnded.await(10, TimeUnit.SECONDS).shouldBeTrue() }
            // an upload aborted before the client sent its request never reaches the server
            waitUntil { uploads.active.get() == 0 }
            uploads.completed.get().shouldBeZero()
            other.manifest("dst", "v1").shouldBeNull()
        }
    }

    /**
     * Runs [operation] on a new thread with a client of [registry] (and [others]), interrupts it once the transfers of
     * all [blobs] started and checks that it throws `InterruptedException` promptly and leaves no threads behind.
     */
    private fun interrupted(blobs: List<Digest>, vararg others: FakeRegistry, operation: (RegistryClient, ProgressListener) -> Unit) {
        val baseline = TestThreads.platformThreads()
        (val listener, val events) = events()
        val failure = AtomicReference<Throwable>()
        registry.client(*others).use { own ->
            val caller = Thread.ofVirtual().start {
                try {
                    operation(own, listener)
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            waitUntil { events.filter { it.kind == ProgressEvent.Kind.STARTED }.map { it.descriptor.digest }.containsAll(blobs) }
            withClue("the client's selector threads") { (TestThreads.kircPlatformThreads() - baseline).shouldNotBeEmpty() }

            caller.interrupt()

            withClue("the operation stopped") { caller.join(Duration.ofSeconds(10)).shouldBeTrue() }
        }
        failure.get().shouldBeInstanceOf<InterruptedException>()
        Transfers.alive.get().shouldBeZero()
        TestThreads.awaitEnded(baseline)
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `a failing upload cancels the other uploads and their sessions`() {
        // a large blob whose upload never finishes, and a small one whose upload fails
        val big = Descriptor("application/octet-stream", Digest.of("big".encodeToByteArray()), 1L shl 40)
        val small = "small".encodeToByteArray()
        val graph = ImageGraph(
            Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(small), 0),
            emptyList(),
            listOf(big, Descriptor("application/octet-stream", Digest.of(small), small.size.toLong())),
        )
        val blobs = object : BlobProvider {
            override fun open(descriptor: Descriptor) = if (descriptor == big) {
                BlobSource.of({ ZeroInputStream() }, big.size, big.digest)
            } else {
                BlobSource.of(small)
            }
        }
        val hanging = AtomicReference<String>()
        val aborted = CountDownLatch(1)
        registry.upload = { id, exchange ->
            when {
                exchange.requestMethod == "PATCH" -> {
                    hanging.set(id)
                    hang(exchange, aborted)
                    true
                }

                exchange.requestMethod == "PUT" -> {
                    waitUntil { hanging.get() != null }
                    exchange.respond(500, "no")
                    true
                }

                else -> false
            }
        }
        val pusher = Pusher(client, registry.reference("app:v1"), 5, ProgressListener.NONE, null)

        shouldThrow<UnexpectedStatusException> { pusher.push(graph, blobs) }

        aborted.await(10, TimeUnit.SECONDS).shouldBeTrue()
        waitUntil { hanging.get() in registry.cancelledUploads }
    }

    @Test
    fun `a manifest with subject maintains the referrers tag without referrers API`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val signature = ImageBuilder.artifact(image.root, "application/vnd.example.signature")
        val sbom = ImageBuilder.artifact(image.root, "application/vnd.example.sbom")

        images.push(registry.reference("app@${signature.digest}"), signature.source())
        images.push(registry.reference("app@${sbom.digest}"), sbom.source())
        images.push(registry.reference("app@${sbom.digest}"), sbom.source())

        (val tagMediaType = mediaType, val tagBytes = bytes) = registry.manifest("app", "sha256-${image.digest.hex}")!!
        tagMediaType shouldBe MediaTypes.OCI_INDEX
        val referrers = ImageIndex.parse(tagBytes).manifests
        referrers.map { it.digest }.shouldContainExactly(signature.digest, sbom.digest)
        referrers.map { it.artifactType }.shouldContainExactly("application/vnd.example.signature", "application/vnd.example.sbom")
        client.referrers(registry.repository("app"), image.digest).map { it.digest }.shouldContainExactly(signature.digest, sbom.digest)

        // a registry with referrers API needs no tag
        registry.referrersApi = true
        images.push(registry.reference("api@${signature.digest}"), signature.source())
        registry.manifest("api", "sha256-${image.digest.hex}").shouldBeNull()
    }

    @Test
    fun `the referrers tag of a sha512 subject is truncated as the spec says`() {
        val bytes = "subject".encodeToByteArray()
        val subject = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(bytes, Digest.Algorithm.SHA512), bytes.size.toLong())
        val signature = ImageBuilder.artifact(subject, "application/vnd.example.signature")

        images.push(registry.reference("app@${signature.digest}"), signature.source())

        registry.manifest("app", "sha512-${subject.digest.hex.take(64)}").shouldNotBeNull()
        client.referrers(registry.repository("app"), subject.digest).map { it.digest }.shouldContainExactly(signature.digest)
    }

    // -------------------------------------------------------------------------------------------------------- copy

    @Test
    fun `copy between registries keeps the digest, a subset gets a new index`() {
        FakeRegistry().use { other ->
            val image = ImageBuilder.multiPlatform()
            registry.put("src", image, "v1")
            val both = registry.client(other).also { toClose += it }
            (val listener, val events) = events()

            val all = both.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), TransferOption.progress(listener))

            all.digest shouldBe image.digest
            other.manifest("dst", "v1")!!.bytes shouldBe image.manifestBytes()
            image.blobs.forEach { [digest, bytes] -> other.blob("dst", digest) shouldBe bytes }
            events.filter { it.kind == ProgressEvent.Kind.COMPLETED } shouldHaveSize image.blobs.size

            val subset = both.images().copy(
                registry.reference("src:v1"),
                other.reference("dst:arm"),
                PlatformFilter.matching(arm64, armV7),
            )
            subset.digest shouldNotBe image.digest
            val armPlatforms = ImageIndex.parse(other.manifest("dst", "arm")!!.bytes).manifests.mapNotNull { it.platform }
            armPlatforms.shouldContainAll(arm64, armV7) shouldNotContain amd64

            // all platforms by default
            val allAgain = both.images().copy(registry.reference("src:v1"), other.reference("dst:again"))
            allAgain.digest shouldBe image.digest
            val one = both.images().copy(registry.reference("src:v1"), other.reference("dst:one"), PlatformFilter.single(amd64))
            one.digest shouldBe both.images().resolve(registry.reference("src:v1"), amd64).manifestDigest
        }
    }

    @Test
    fun `copy within a registry mounts, with another destination client too`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("src", image, "v1")
        (val listener, val events) = events()

        images.copy(registry.reference("src:v1"), registry.reference("dst:v1"), TransferOption.progress(listener))

        events.map { it.kind }.toSet().shouldContainExactly(ProgressEvent.Kind.QUEUED, ProgressEvent.Kind.MOUNTED)
        withClue("only configs are read, for the platforms") {
            registry.server.requests.filter { it.method == "GET" && "/blobs/" in it.path }.map { it.path.substringAfterLast('/') }
                .forAll { Digest.parse(it) shouldBeIn image.blobs.keys }
        }
        registry.manifest("dst", "v1")!!.bytes shouldBe image.manifestBytes()

        events.clear()
        registry.client().use { destination ->
            images.copy(
                registry.reference("src:v1"),
                registry.reference("dst2:v1"),
                CopyOption.destinationClient(destination),
                CopyOption.NO_MOUNT,
                TransferOption.progress(listener),
            )
        }
        events.map { it.kind }.toSet().shouldContain(ProgressEvent.Kind.COMPLETED) shouldNotContain ProgressEvent.Kind.MOUNTED
        registry.manifest("dst2", "v1")!!.bytes shouldBe image.manifestBytes()
    }

    @Test
    fun `copy with referrers`() {
        FakeRegistry().use { other ->
            val image = ImageBuilder.multiPlatform(attestations = false)
            registry.put("src", image, "v1")
            registry.referrersApi = true
            val signature = ImageBuilder.artifact(image.root, "application/vnd.example.signature")
            val signatureOfSignature = ImageBuilder.artifact(signature.root, "application/vnd.example.signature", "nested")
            registry.put("src", signature, null)
            registry.put("src", signatureOfSignature, null)
            val both = registry.client(other).also { toClose += it }

            both.images().copy(registry.reference("src:v1"), other.reference("dst:v1"))
            other.manifest("dst", signature.digest.toString()).shouldBeNull()

            both.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), CopyOption.INCLUDE_REFERRERS)

            other.manifest("dst", signature.digest.toString())!!.bytes shouldBe signature.manifestBytes()
            other.manifest("dst", signatureOfSignature.digest.toString())!!.bytes shouldBe signatureOfSignature.manifestBytes()
            // the destination has no referrers API: the referrers tags were written
            both.referrers(other.repository("dst"), image.digest).map { it.digest }.shouldContainExactly(signature.digest)
            both.referrers(other.repository("dst"), signature.digest).map { it.digest }.shouldContainExactly(signatureOfSignature.digest)
        }
    }

    @Test
    fun `a corrupt source blob fails the copy with a digest mismatch`() {
        FakeRegistry().use { other ->
            // a small layer (uploaded with POST + PUT) and a large one (streamed PATCH)
            val random = Random.nextBytes(3 * 1024 * 1024)
            val large = TestLayer(random, Digest.of(random), MediaTypes.OCI_LAYER_TAR)
            val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("small"), large))
            registry.put("src", image, "v1")
            val both = registry.client(other).also { toClose += it }
            for ([i, layer] in manifestOf(image).layers.map { it.digest }.withIndex()) {
                val original = registry.blobs("src").getValue(layer)
                registry.blobs("src")[layer] = original.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }

                shouldThrow<DigestMismatchException> { both.images().copy(registry.reference("src:v1"), other.reference("dst$i:v1")) }
                other.blob("dst$i", layer).shouldBeNull()
                other.manifest("dst$i", "v1").shouldBeNull()
                registry.blobs("src")[layer] = original
            }
        }
    }

    @Test
    fun `a copy resumes a broken source download with Range`() {
        FakeRegistry().use { other ->
            val random = Random.nextBytes(3 * 1024 * 1024)
            val layer = Digest.of(random)
            registry.put("src", ImageBuilder.image(amd64, layers = listOf(TestLayer(random, layer, MediaTypes.OCI_LAYER_TAR))), "v1")
            val broken = AtomicBoolean()
            registry.blobGet = { _, digest, exchange ->
                if (digest == layer && broken.compareAndSet(false, true)) {
                    exchange.sendResponseHeaders(200, random.size.toLong())
                    exchange.responseBody.write(random, 0, random.size / 2)
                    exchange.responseBody.flush()
                    // the connection breaks while the destination upload streams the blob
                    exchange.close()
                    true
                } else {
                    false
                }
            }

            registry.client(other) { maxAttempts(3) }.use { it.images().copy(registry.reference("src:v1"), other.reference("dst:v1")) }

            other.blob("dst", layer) shouldBe random
            // one resume from where the download broke, not a restart. The offset is what the client received, which
            // can be a few bytes short of what the server sent: the JDK HttpClient can drop the tail of the last read
            // when the connection closes (seen on slow CI runners), so the test cannot expect exactly half.
            val ranges = registry.server.requests.filter { it.path.endsWith(layer.toString()) }.mapNotNull { it.headers["Range"] }
            ranges.shouldHaveSize(1).forAll { it shouldMatch "bytes=\\d+-" }
            ranges.single().removePrefix("bytes=").removeSuffix("-").toLong().shouldBeBetween(1L, random.size / 2L)
        }
    }

    @Test
    fun `copy skips blobs the destination has`() {
        FakeRegistry().use { other ->
            val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a"), ImageBuilder.layer("b")))
            registry.put("src", image, "v1")
            val present = manifestOf(image).layers.first().digest
            other.blobs("dst")[present] = image.blobs.getValue(present)
            val both = registry.client(other).also { toClose += it }
            (val listener, val events) = events()

            val result = both.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), TransferOption.progress(listener))

            val finals =
                events.filter {
                    it.kind != ProgressEvent.Kind.QUEUED &&
                        it.kind != ProgressEvent.Kind.STARTED &&
                        it.kind != ProgressEvent.Kind.PROGRESS
                }.associate { it.descriptor.digest to it.kind }
            finals.shouldHaveSize(image.blobs.size).shouldContain(present, ProgressEvent.Kind.EXISTED)
            finals.filterKeys { it != present }.values.shouldContainOnly(ProgressEvent.Kind.COMPLETED)
            result.transferredBytes shouldBe image.blobs.values.sumOf { it.size.toLong() } - image.blobs.getValue(present).size
            registry.server.requests.filter { it.method == "GET" && it.path.endsWith(present.toString()) }.shouldBeEmpty()
            image.blobs.forEach { [digest, bytes] -> other.blob("dst", digest) shouldBe bytes }
        }
    }

    @Test
    fun `copy of a missing image is not found`() {
        shouldThrow<NotFoundException> { images.copy(registry.reference("missing:v1"), registry.reference("dst:v1")) }
    }

    // ------------------------------------------------------------------------------------------------------ helpers

    /** Endless zeros. */
    private class ZeroInputStream : InputStream() {
        override fun read(): Int = 0

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            Arrays.fill(b, off, off + len, 0)
            return len
        }
    }

    private fun manifestOf(image: TestImage) = ImageManifest.parse(image.manifestBytes())

    companion object {
        /** Sends a bit of a body and then waits until the client goes away (or the server stops), counting down [aborted]. */
        fun hang(exchange: HttpExchange, aborted: CountDownLatch) {
            try {
                if (exchange.requestMethod == "PATCH" || exchange.requestMethod == "PUT") {
                    // read until the client aborts the request (its body is far larger than socket buffers)
                    val buffer = ByteArray(64 * 1024)
                    while (exchange.requestBody.read(buffer) >= 0) {
                        // discard
                    }
                    aborted.countDown()
                } else {
                    // chunked (no Content-Length): a length differing from the descriptor size fails the download up front
                    exchange.sendResponseHeaders(200, 0)
                    val out = exchange.responseBody
                    while (true) {
                        out.write(ByteArray(1))
                        out.flush()
                        Thread.sleep(50)
                    }
                }
            } catch (e: IOException) {
                aborted.countDown()
                throw e
            } catch (e: InterruptedException) {
                aborted.countDown()
                throw e
            }
        }

        /**
         * Reads upload bodies slowly until they end or the client aborts, counting the uploads [active] and those whose
         * whole body arrived ([completed]). Answers nothing, the client is expected to be gone.
         */
        class SlowUploads {
            val active = AtomicInteger()
            val completed = AtomicInteger()

            fun read(exchange: HttpExchange) {
                active.incrementAndGet()
                val length = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
                var total = 0L
                try {
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = exchange.requestBody.read(buffer)
                        if (read < 0) break
                        total += read
                        Thread.sleep(5)
                    }
                    if (length != null && total == length) completed.incrementAndGet()
                } catch (_: IOException) {
                    // the client aborted the upload
                } finally {
                    active.decrementAndGet()
                    exchange.close()
                }
            }
        }

        /** Sends a blob response of [size] bytes very slowly until the client aborts, then counts down [aborted]. */
        fun dribble(exchange: HttpExchange, size: Long, aborted: CountDownLatch) {
            try {
                exchange.sendResponseHeaders(200, size)
                val out = exchange.responseBody
                while (true) {
                    out.write(ByteArray(1024))
                    out.flush()
                    Thread.sleep(50)
                }
            } catch (e: IOException) {
                aborted.countDown()
                throw e
            }
        }

        fun waitUntil(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!condition()) {
                check(System.nanoTime() < deadline) { "condition not met in time" }
                Thread.sleep(20)
            }
        }
    }
}
