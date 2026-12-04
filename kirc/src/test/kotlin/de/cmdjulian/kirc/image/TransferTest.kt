package de.cmdjulian.kirc.image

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
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.respond
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        assertThat(Transfers.alive.get()).describedAs("transfer threads left").isZero()
    }

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val armV7 = Platform("linux", "arm", "v7")

    private fun events(): Pair<ProgressListener, MutableList<ProgressEvent>> {
        val events = CopyOnWriteArrayList<ProgressEvent>()
        return ProgressListener { events += it } to events
    }

    private fun blobFile(layout: Path, digest: Digest): Path = layout.resolve("blobs/sha256/${digest.hex}")

    private fun layoutIndex(layout: Path): ImageIndex = ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json")))

    // -------------------------------------------------------------------------------------------------------- pull

    @Test
    fun `pull of all platforms writes an OCI layout with the original index`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")
        val (listener, events) = events()

        val result = images.pull(registry.reference("app:v1"), dir, PullOptions.builder().platforms(PlatformFilter.all()).progress(listener).build())

        assertThat(result.digest).isEqualTo(image.digest)
        assertThat(result.manifests.map { it.digest }).hasSize(7).last().isEqualTo(image.digest)
        assertThat(result.blobs.map { it.digest }).containsExactlyInAnyOrderElementsOf(image.blobs.keys)
        assertThat(result.transferredBytes).isEqualTo(image.blobs.values.sumOf { it.size.toLong() })
        assertThat(Files.readString(dir.resolve("oci-layout"))).isEqualTo("""{"imageLayoutVersion":"1.0.0"}""")
        (image.blobs + image.manifests.mapValues { it.value.second }).forEach { (digest, bytes) ->
            assertThat(Files.readAllBytes(blobFile(dir, digest))).describedAs("$digest").isEqualTo(bytes)
        }
        val entry = layoutIndex(dir).manifests.single()
        assertThat(entry.digest).isEqualTo(image.digest)
        assertThat(entry.mediaType).isEqualTo(MediaTypes.OCI_INDEX)
        assertThat(entry.annotations).containsEntry(Annotations.REF_NAME, "v1")
            .containsEntry(Annotations.CONTAINERD_IMAGE_NAME, "${registry.registry}/app:v1")
        Files.walk(dir).use { files -> assertThat(files.filter { it.fileName.toString().endsWith(".part") }.toList()).isEmpty() }

        // every blob: STARTED, PROGRESS…, COMPLETED with all bytes
        val byBlob = events.groupBy { it.descriptor.digest }
        assertThat(byBlob.keys).containsExactlyInAnyOrderElementsOf(image.blobs.keys)
        byBlob.forEach { (digest, blobEvents) ->
            assertThat(blobEvents.first().kind).isEqualTo(ProgressEvent.Kind.STARTED)
            assertThat(blobEvents.last().kind).isEqualTo(ProgressEvent.Kind.COMPLETED)
            assertThat(blobEvents.last().bytes).isEqualTo(image.blobs.getValue(digest).size.toLong())
            assertThat(blobEvents.filter { it.kind == ProgressEvent.Kind.PROGRESS }.last().bytes).isEqualTo(blobEvents.last().total)
        }

        // again: everything exists, nothing is downloaded
        events.clear()
        val again = images.pull(registry.reference("app:v1"), dir, PullOptions.builder().platforms(PlatformFilter.all()).progress(listener).build())
        assertThat(again.transferredBytes).isZero()
        assertThat(events.map { it.kind }.toSet()).containsExactly(ProgressEvent.Kind.EXISTED)
        assertThat(layoutIndex(dir).manifests).hasSize(1)
    }

    @Test
    fun `pull of one platform stores its manifest as the image`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image)

        val result = images.pull(registry.reference("app"), dir, PullOptions.builder().platforms(PlatformFilter.single(armV7)).build())

        val resolved = images.resolve(registry.reference("app"), armV7)
        assertThat(result.digest).isEqualTo(resolved.manifestDigest)
        assertThat(result.root.platform).isEqualTo(armV7)
        assertThat(result.manifests).hasSize(1)
        assertThat(result.blobs.map { it.digest }).containsExactlyInAnyOrderElementsOf(resolved.imageManifest.layers.map { it.digest } + resolved.config.digest)
        val entry = layoutIndex(dir).manifests.single()
        assertThat(entry.digest).isEqualTo(resolved.manifestDigest)
        assertThat(entry.platform).isEqualTo(armV7)
        assertThat(Files.exists(blobFile(dir, image.digest))).isFalse()

        // a second image is added to the layout, the same name replaces its entry
        registry.put("other", ImageBuilder.image(amd64))
        images.pull(registry.reference("other"), dir, PullOptions.builder().platforms(PlatformFilter.all()).build())
        images.pull(registry.reference("app"), dir, PullOptions.builder().platforms(PlatformFilter.single(arm64)).build())
        assertThat(layoutIndex(dir).manifests.map { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] })
            .containsExactly("${registry.registry}/other:latest", "${registry.registry}/app:latest")
        assertThat(layoutIndex(dir).manifests.last().platform).isEqualTo(arm64)
    }

    @Test
    fun `pull of a platform subset builds a new index with their attestations`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image)

        val result = images.pull(registry.reference("app"), dir, PullOptions.builder().platforms(PlatformFilter.matching(amd64, arm64)).build())

        assertThat(result.digest).isNotEqualTo(image.digest)
        val index = ImageIndex.parse(Files.readAllBytes(blobFile(dir, result.digest)))
        assertThat(index.mediaType).isEqualTo(MediaTypes.OCI_INDEX)
        val original = ImageIndex.parse(image.manifestBytes()).manifests
        val kept = original.filter { it.platform == amd64 || it.platform == arm64 }
        val keptAttestations = original.filter { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] in kept.map { k -> k.digest.toString() } }
        assertThat(index.manifests).containsExactlyElementsOf(kept + keptAttestations)
        assertThat(Digest.of(Files.readAllBytes(blobFile(dir, result.digest)))).isEqualTo(result.digest)

        // all platforms matching keeps the original index
        val all = images.pull(registry.reference("app"), dir, PullOptions.builder().platforms(PlatformFilter.matching(amd64, arm64, armV7)).build())
        assertThat(all.digest).isEqualTo(image.digest)
        assertThatThrownBy { images.pull(registry.reference("app"), dir, PullOptions.builder().platforms(PlatformFilter.matching(Platform("windows", "amd64"))).build()) }
            .isInstanceOf(PlatformNotFoundException::class.java)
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

        assertThat(failures).isEmpty()
        assertThat(layoutIndex(dir).manifests.map { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] })
            .containsExactlyInAnyOrderElementsOf(names.map { "${registry.registry}/$it:latest" })
    }

    @Test
    fun `a pull of a missing reference creates no layout`(@TempDir dir: Path) {
        assertThatThrownBy { images.pull(registry.reference("missing"), dir.resolve("layout")) }.isInstanceOf(NotFoundException::class.java)
        assertThat(Files.exists(dir.resolve("layout"))).isFalse()
    }

    @Test
    fun `pull into a callback sink`() {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a"), ImageBuilder.layer("b")), docker = true)
        registry.put("app", image)
        val received = java.util.concurrent.ConcurrentHashMap<Digest, ByteArray>()
        val finished = AtomicReference<Descriptor>()
        val sink = object : ImageSink {
            override fun contains(descriptor: Descriptor) = false

            override fun writeBlob(descriptor: Descriptor, content: InputStream) {
                received[descriptor.digest] = content.readAllBytes()
            }

            override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) {
                received[descriptor.digest] = bytes
            }

            override fun finish(reference: de.cmdjulian.kirc.model.ImageReference, root: Descriptor) = finished.set(root)
        }

        images.pull(registry.reference("app"), sink)

        assertThat(received.keys).containsExactlyInAnyOrderElementsOf(image.blobs.keys + image.digest)
        assertThat(finished.get().mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST)
        assertThat(finished.get().digest).isEqualTo(image.digest)
    }

    @Test
    fun `a corrupt blob fails the pull and leaves nothing behind`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a")))
        registry.put("app", image)
        val layer = manifestOf(image).layers.single().digest
        registry.blobs("app")[layer] = Random.nextBytes(image.blobs.getValue(layer).size)

        assertThatThrownBy { images.pull(registry.reference("app"), dir) }.isInstanceOf(DigestMismatchException::class.java)

        assertThat(Files.exists(blobFile(dir, layer))).isFalse()
        assertThat(Files.exists(dir.resolve("index.json"))).isFalse()
        Files.walk(dir).use { files -> assertThat(files.filter { it.fileName.toString().endsWith(".part") }.toList()).isEmpty() }
    }

    @Test
    fun `a broken download is resumed with Range`(@TempDir dir: Path) {
        val random = Random.nextBytes(3 * 1024 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(random, Digest.of(random), MediaTypes.OCI_LAYER_TAR)))
        registry.put("app", image)
        val broken = java.util.concurrent.atomic.AtomicBoolean()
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

        assertThat(Files.readAllBytes(blobFile(dir, Digest.of(random)))).isEqualTo(random)
        assertThat(registry.server.requests.filter { it.path.endsWith(Digest.of(random).toString()) }.mapNotNull { it.headers["Range"] }).hasSize(1)
    }

    @Test
    fun `chunked push reports progress across chunks`(@TempDir dir: Path) {
        val random = Random.nextBytes(3 * 1024 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(random, Digest.of(random), MediaTypes.OCI_LAYER_TAR)))
        val (listener, events) = events()

        registry.client { chunkSize(1024L * 1024) }.use {
            it.images().push(registry.reference("chunked:v1"), image.writeLayout(dir), PushOptions.builder().progress(listener).build())
        }

        assertThat(registry.blob("chunked", Digest.of(random))).isEqualTo(random)
        val layerEvents = events.filter { it.descriptor.digest == Digest.of(random) }
        assertThat(layerEvents.first().kind).isEqualTo(ProgressEvent.Kind.STARTED)
        assertThat(layerEvents.last().kind).isEqualTo(ProgressEvent.Kind.COMPLETED)
        val progress = layerEvents.filter { it.kind == ProgressEvent.Kind.PROGRESS }.map { it.bytes }
        assertThat(progress).isSorted().hasSizeGreaterThan(3).last().isEqualTo(random.size.toLong())
        assertThat(registry.server.requests.count { it.method == "PATCH" }).isEqualTo(3)
    }

    @Test
    fun `a chunked copy requests every source chunk once with Range`() {
        FakeRegistry().use { other ->
            val random = Random.nextBytes(3 * 1024 * 1024 + 17)
            val layer = Digest.of(random)
            val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(random, layer, MediaTypes.OCI_LAYER_TAR)))
            registry.put("src", image, "v1")
            val (listener, events) = events()

            registry.client(other) { chunkSize(1024L * 1024) }.use {
                it.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), CopyOptions.builder().progress(listener).build())
            }

            assertThat(other.blob("dst", layer)).isEqualTo(random)
            // one GET per chunk, each for exactly the bytes of the chunk, not the blob again from its start
            val gets = registry.server.requests.filter { it.method == "GET" && it.path.endsWith(layer.toString()) }
            assertThat(gets.map { it.headers["Range"] })
                .containsExactly("bytes=0-1048575", "bytes=1048576-2097151", "bytes=2097152-3145727", "bytes=3145728-3145744")
            assertThat(other.server.requests.count { it.method == "PATCH" }).isEqualTo(4)
            val progress = events.filter { it.descriptor.digest == layer && it.kind == ProgressEvent.Kind.PROGRESS }.map { it.bytes }
            assertThat(progress).isSorted().last().isEqualTo(random.size.toLong())
        }
    }

    @Test
    fun `a refused mount falls back to an upload`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a"), ImageBuilder.layer("b")))
        registry.put("src", image, "v1")
        registry.mountDenied += listOf("pushed", "copied")
        val (listener, events) = events()
        val finals = setOf(ProgressEvent.Kind.COMPLETED, ProgressEvent.Kind.EXISTED, ProgressEvent.Kind.MOUNTED)

        images.push(registry.reference("pushed:v1"), image.writeLayout(dir), PushOptions.builder().mountFrom(registry.repository("src")).progress(listener).build())

        assertThat(events.filter { it.kind in finals }.map { it.kind }).hasSize(image.blobs.size).containsOnly(ProgressEvent.Kind.COMPLETED)
        image.blobs.forEach { (digest, bytes) -> assertThat(registry.blob("pushed", digest)).isEqualTo(bytes) }

        events.clear()
        images.copy(registry.reference("src:v1"), registry.reference("copied:v1"), CopyOptions.builder().progress(listener).build())

        assertThat(events.filter { it.kind in finals }.map { it.kind }).hasSize(image.blobs.size).containsOnly(ProgressEvent.Kind.COMPLETED)
        image.blobs.forEach { (digest, bytes) -> assertThat(registry.blob("copied", digest)).isEqualTo(bytes) }
        assertThat(registry.manifest("copied", "v1")!!.second).isEqualTo(image.manifestBytes())
        val mounts = registry.server.requests.filter { it.method == "POST" && "/copied/" in it.path && "mount=" in it.uri.rawQuery.orEmpty() }
        assertThat(mounts).hasSize(image.blobs.size)
    }

    @Test
    fun `a source blob that does not match its digest fails the push`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val layout = image.writeLayout(dir)
        val layer = manifestOf(image).layers.single().digest
        val file = blobFile(layout, layer)
        Files.write(file, Files.readAllBytes(file).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })

        assertThatThrownBy { images.push(registry.reference("bad:v1"), layout) }.isInstanceOf(DigestMismatchException::class.java)
        assertThat(registry.blob("bad", layer)).isNull()
        assertThat(registry.manifest("bad", "v1")).isNull()
    }

    @Test
    fun `downloads run in parallel up to the limit`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..8).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        registry.blobGet = { _, _, _ ->
            Thread.sleep(100)
            false
        }

        images.pull(registry.reference("app"), dir, PullOptions.builder().parallelism(2).build())
        assertThat(registry.maxBlobGetsInFlight.get()).isEqualTo(2)

        registry.maxBlobGetsInFlight.set(0)
        images.pull(registry.reference("app"), dir.resolve("default"))
        assertThat(registry.maxBlobGetsInFlight.get()).isEqualTo(3)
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
            if (digest !in layers) {
                false
            } else if (digest == broken) {
                // fails only once every layer download reached the server, so each of the others must be aborted (a
                // fixed sleep let a download start after the failure on a slow runner, which then never counted down)
                reached.incrementAndGet()
                waitUntil { reached.get() == layers.size }
                exchange.respond(500, "broken")
                true
            } else {
                reached.incrementAndGet()
                hang(exchange, aborted)
                true
            }
        }
        val started = System.nanoTime()

        assertThatThrownBy { images.pull(registry.reference("app"), dir, PullOptions.builder().parallelism(10).build()) }
            .isInstanceOf(UnexpectedStatusException::class.java)

        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)).isLessThan(10)
        assertThat(Transfers.alive.get()).isZero()
        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the server saw the other downloads aborted").isTrue()
        Files.walk(dir).use { files -> assertThat(files.filter { it.fileName.toString().endsWith(".part") }.toList()).isEmpty() }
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
        val (listener, events) = events()
        val failure = AtomicReference<Throwable>()
        registry.client().use { own ->
            val caller = Thread.ofVirtual().start {
                try {
                    own.images().pull(registry.reference("app"), dir, PullOptions.builder().parallelism(10).progress(listener).build())
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            waitUntil { events.count { it.kind == ProgressEvent.Kind.STARTED } == image.blobs.size }
            assertThat(TestThreads.kircPlatformThreads() - baseline).describedAs("the client's selector threads").isNotEmpty()

            caller.interrupt()

            assertThat(caller.join(java.time.Duration.ofSeconds(10))).isTrue()
        }
        assertThat(failure.get()).isInstanceOf(InterruptedException::class.java)
        assertThat(Transfers.alive.get()).isZero()
        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the server saw every download aborted").isTrue()
        Files.walk(dir).use { files -> assertThat(files.filter { it.fileName.toString().endsWith(".part") }.toList()).isEmpty() }
        TestThreads.awaitEnded(baseline)
    }

    // -------------------------------------------------------------------------------------------------------- push

    @Test
    fun `push of an OCI layout is byte-exact, then exists, then mounts`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform(docker = true)
        val layout = image.writeLayout(dir.resolve("layout"), "v1")
        val (listener, events) = events()

        val result = images.push(registry.reference("pushed:v1"), layout, PushOptions.builder().progress(listener).build())

        assertThat(result.digest).isEqualTo(image.digest)
        assertThat(registry.manifest("pushed", "v1")).isNotNull()
        assertThat(registry.manifest("pushed", "v1")!!.second).isEqualTo(image.manifestBytes())
        assertThat(registry.manifest("pushed", "v1")!!.first).isEqualTo(MediaTypes.DOCKER_MANIFEST_LIST)
        image.manifests.forEach { (digest, manifest) -> assertThat(registry.manifest("pushed", digest.toString())!!.second).isEqualTo(manifest.second) }
        image.blobs.forEach { (digest, bytes) -> assertThat(registry.blob("pushed", digest)).isEqualTo(bytes) }
        assertThat(events.filter { it.kind == ProgressEvent.Kind.COMPLETED }.map { it.descriptor.digest }).containsExactlyInAnyOrderElementsOf(image.blobs.keys)
        assertThat(result.transferredBytes).isEqualTo(image.blobs.values.sumOf { it.size.toLong() })
        // manifests children first, the index by tag last
        val manifestPuts = registry.server.requests.filter { it.method == "PUT" && "/manifests/" in it.path }.map { it.path.substringAfterLast('/') }
        assertThat(manifestPuts.last()).isEqualTo("v1")
        assertThat(manifestPuts.dropLast(1)).containsExactlyInAnyOrderElementsOf(image.manifests.keys.filter { it != image.digest }.map { it.toString() })

        events.clear()
        images.push(registry.reference("pushed:v2"), ImageSource.ociLayout(layout, "v1"), PushOptions.builder().progress(listener).build())
        assertThat(events.map { it.kind }.toSet()).containsExactly(ProgressEvent.Kind.EXISTED)

        events.clear()
        val mounted = images.push(
            registry.reference("mounted:v1"),
            layout,
            PushOptions.builder().progress(listener).mountFrom(registry.repository("pushed")).build(),
        )
        assertThat(events.map { it.kind }.toSet()).containsExactly(ProgressEvent.Kind.MOUNTED)
        assertThat(mounted.transferredBytes).isZero()
        assertThat(registry.manifest("mounted", "v1")!!.second).isEqualTo(image.manifestBytes())
    }

    @Test
    fun `push of a single platform of a layout`(@TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        val layout = image.writeLayout(dir)

        val result = images.push(registry.reference("single:v1"), ImageSource.ociLayout(layout), PushOptions.builder().platforms(PlatformFilter.single(arm64)).build())

        assertThat(result.root.platform).isEqualTo(arm64)
        assertThat(Digest.of(registry.manifest("single", "v1")!!.second)).isEqualTo(result.digest)
        assertThat(registry.blobs("single")).hasSize(3)
    }

    @Test
    fun `layouts with several images need a name`(@TempDir dir: Path) {
        val layout = ImageBuilder.image(amd64).writeLayout(dir)
        val index = ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json")))
        Files.write(layout.resolve("index.json"), index.copy(manifests = index.manifests + index.manifests.single().copy(annotations = mapOf(Annotations.REF_NAME to "other"))).encode())

        assertThatThrownBy { images.push(registry.reference("x:v1"), layout) }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("latest, other")
        assertThatThrownBy { images.push(registry.reference("x:v1"), ImageSource.ociLayout(layout, "missing")) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(images.push(registry.reference("x:v1"), ImageSource.ociLayout(layout, "other")).root.digest).isEqualTo(index.manifests.single().digest)
        assertThatThrownBy { images.push(registry.reference("x:v1"), dir.resolve("nothing")) }.isInstanceOf(de.cmdjulian.kirc.CorruptArchiveException::class.java)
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
            own.images().push(registry.reference("app:v1"), layout, PushOptions.builder().parallelism(10).progress(listener).build())
        }

        // what the socket buffers held is still read, but no upload is sent completely
        waitUntil { uploads.active.get() == 0 }
        assertThat(uploads.completed.get()).describedAs("uploads received completely").isZero()
        assertThat(registry.manifest("app", "v1")).isNull()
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
                own.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), CopyOptions.builder().parallelism(10).progress(listener).build())
            }

            assertThat(downloadsEnded.await(10, TimeUnit.SECONDS)).describedAs("the source saw every download aborted").isTrue()
            // an upload aborted before the client sent its request never reaches the server
            waitUntil { uploads.active.get() == 0 }
            assertThat(uploads.completed.get()).isZero()
            assertThat(other.manifest("dst", "v1")).isNull()
        }
    }

    /**
     * Runs [operation] on a new thread with a client of [registry] (and [others]), interrupts it once the transfers of
     * all [blobs] started and checks that it throws `InterruptedException` promptly and leaves no threads behind.
     */
    private fun interrupted(blobs: List<Digest>, vararg others: FakeRegistry, operation: (RegistryClient, ProgressListener) -> Unit) {
        val baseline = TestThreads.platformThreads()
        val (listener, events) = events()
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
            assertThat(TestThreads.kircPlatformThreads() - baseline).describedAs("the client's selector threads").isNotEmpty()

            caller.interrupt()

            assertThat(caller.join(java.time.Duration.ofSeconds(10))).describedAs("the operation stopped").isTrue()
        }
        assertThat(failure.get()).isInstanceOf(InterruptedException::class.java)
        assertThat(Transfers.alive.get()).isZero()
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

        assertThatThrownBy { pusher.push(graph, blobs) }
            .isInstanceOf(UnexpectedStatusException::class.java)

        assertThat(aborted.await(10, TimeUnit.SECONDS)).isTrue()
        waitUntil { hanging.get() in registry.cancelledUploads }
    }

    @Test
    fun `a manifest with subject maintains the referrers tag without referrers API`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val signature = ImageBuilder.artifact(image.root, "application/vnd.example.signature")
        val sbom = ImageBuilder.artifact(image.root, "application/vnd.example.sbom")

        images.push(registry.reference("app@${signature.digest}"), signature.source())
        images.push(registry.reference("app@${sbom.digest}"), sbom.source())
        images.push(registry.reference("app@${sbom.digest}"), sbom.source())

        val tag = registry.manifest("app", "sha256-${image.digest.hex}")!!
        assertThat(tag.first).isEqualTo(MediaTypes.OCI_INDEX)
        val referrers = ImageIndex.parse(tag.second).manifests
        assertThat(referrers.map { it.digest }).containsExactly(signature.digest, sbom.digest)
        assertThat(referrers.map { it.artifactType }).containsExactly("application/vnd.example.signature", "application/vnd.example.sbom")
        assertThat(client.referrers(registry.repository("app"), image.digest).map { it.digest }).containsExactly(signature.digest, sbom.digest)

        // a registry with referrers API needs no tag
        registry.referrersApi = true
        images.push(registry.reference("api@${signature.digest}"), signature.source())
        assertThat(registry.manifest("api", "sha256-${image.digest.hex}")).isNull()
    }

    @Test
    fun `the referrers tag of a sha512 subject is truncated as the spec says`() {
        val bytes = "subject".encodeToByteArray()
        val subject = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(bytes, Digest.Algorithm.SHA512), bytes.size.toLong())
        val signature = ImageBuilder.artifact(subject, "application/vnd.example.signature")

        images.push(registry.reference("app@${signature.digest}"), signature.source())

        assertThat(registry.manifest("app", "sha512-${subject.digest.hex.take(64)}")).isNotNull()
        assertThat(client.referrers(registry.repository("app"), subject.digest).map { it.digest }).containsExactly(signature.digest)
    }

    // -------------------------------------------------------------------------------------------------------- copy

    @Test
    fun `copy between registries keeps the digest, a subset gets a new index`() {
        FakeRegistry().use { other ->
            val image = ImageBuilder.multiPlatform()
            registry.put("src", image, "v1")
            val both = registry.client(other).also { toClose += it }
            val (listener, events) = events()

            val all = both.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), CopyOptions.builder().progress(listener).build())

            assertThat(all.digest).isEqualTo(image.digest)
            assertThat(other.manifest("dst", "v1")!!.second).isEqualTo(image.manifestBytes())
            image.blobs.forEach { (digest, bytes) -> assertThat(other.blob("dst", digest)).isEqualTo(bytes) }
            assertThat(events.filter { it.kind == ProgressEvent.Kind.COMPLETED }).hasSize(image.blobs.size)

            val subset = both.images().copy(
                registry.reference("src:v1"),
                other.reference("dst:arm"),
                CopyOptions.builder().platforms(PlatformFilter.matching(arm64, armV7)).build(),
            )
            assertThat(subset.digest).isNotEqualTo(image.digest)
            assertThat(ImageIndex.parse(other.manifest("dst", "arm")!!.second).manifests.mapNotNull { it.platform })
                .contains(arm64, armV7).doesNotContain(amd64)

            // the String overload, all platforms by default
            val allAgain = both.images().copy("${registry.registry}/src:v1", "${other.registry}/dst:again")
            assertThat(allAgain.digest).isEqualTo(image.digest)
            val one = both.images().copy(registry.reference("src:v1"), other.reference("dst:one"), CopyOptions.builder().platforms(PlatformFilter.single(amd64)).build())
            assertThat(one.digest).isEqualTo(both.images().resolve(registry.reference("src:v1"), amd64).manifestDigest)
        }
    }

    @Test
    fun `copy within a registry mounts, with another destination client too`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("src", image, "v1")
        val (listener, events) = events()

        images.copy(registry.reference("src:v1"), registry.reference("dst:v1"), CopyOptions.builder().progress(listener).build())

        assertThat(events.map { it.kind }.toSet()).containsExactly(ProgressEvent.Kind.MOUNTED)
        assertThat(registry.server.requests.filter { it.method == "GET" && "/blobs/" in it.path }.map { it.path.substringAfterLast('/') })
            .describedAs("only configs are read, for the platforms").allMatch { Digest.parse(it) in image.blobs.keys }
        assertThat(registry.manifest("dst", "v1")!!.second).isEqualTo(image.manifestBytes())

        events.clear()
        registry.client().use { destination ->
            images.copy(registry.reference("src:v1"), registry.reference("dst2:v1"), CopyOptions.builder().destination(destination).mount(false).progress(listener).build())
        }
        assertThat(events.map { it.kind }.toSet()).contains(ProgressEvent.Kind.COMPLETED).doesNotContain(ProgressEvent.Kind.MOUNTED)
        assertThat(registry.manifest("dst2", "v1")!!.second).isEqualTo(image.manifestBytes())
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
            assertThat(other.manifest("dst", signature.digest.toString())).isNull()

            both.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), CopyOptions.builder().referrers(true).build())

            assertThat(other.manifest("dst", signature.digest.toString())!!.second).isEqualTo(signature.manifestBytes())
            assertThat(other.manifest("dst", signatureOfSignature.digest.toString())!!.second).isEqualTo(signatureOfSignature.manifestBytes())
            // the destination has no referrers API: the referrers tags were written
            assertThat(both.referrers(other.repository("dst"), image.digest).map { it.digest }).containsExactly(signature.digest)
            assertThat(both.referrers(other.repository("dst"), signature.digest).map { it.digest }).containsExactly(signatureOfSignature.digest)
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
            for ((i, layer) in manifestOf(image).layers.map { it.digest }.withIndex()) {
                val original = registry.blobs("src").getValue(layer)
                registry.blobs("src")[layer] = original.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }

                assertThatThrownBy { both.images().copy(registry.reference("src:v1"), other.reference("dst$i:v1")) }
                    .isInstanceOf(DigestMismatchException::class.java)
                assertThat(other.blob("dst$i", layer)).isNull()
                assertThat(other.manifest("dst$i", "v1")).isNull()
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
            val broken = java.util.concurrent.atomic.AtomicBoolean()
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

            assertThat(other.blob("dst", layer)).isEqualTo(random)
            // one resume from where the download broke, not a restart. The offset is what the client received, which
            // can be a few bytes short of what the server sent: the JDK HttpClient can drop the tail of the last read
            // when the connection closes (seen on slow CI runners), so the test cannot expect exactly half.
            val ranges = registry.server.requests.filter { it.path.endsWith(layer.toString()) }.mapNotNull { it.headers["Range"] }
            assertThat(ranges).hasSize(1).allSatisfy { assertThat(it).matches("bytes=\\d+-") }
            assertThat(ranges.single().removePrefix("bytes=").removeSuffix("-").toLong()).isBetween(1L, random.size / 2L)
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
            val (listener, events) = events()

            val result = both.images().copy(registry.reference("src:v1"), other.reference("dst:v1"), CopyOptions.builder().progress(listener).build())

            val finals = events.filter { it.kind != ProgressEvent.Kind.STARTED && it.kind != ProgressEvent.Kind.PROGRESS }.associate { it.descriptor.digest to it.kind }
            assertThat(finals).hasSize(image.blobs.size).containsEntry(present, ProgressEvent.Kind.EXISTED)
            assertThat(finals.filterKeys { it != present }.values).containsOnly(ProgressEvent.Kind.COMPLETED)
            assertThat(result.transferredBytes).isEqualTo(image.blobs.values.sumOf { it.size.toLong() } - image.blobs.getValue(present).size)
            assertThat(registry.server.requests.filter { it.method == "GET" && it.path.endsWith(present.toString()) }).isEmpty()
            image.blobs.forEach { (digest, bytes) -> assertThat(other.blob("dst", digest)).isEqualTo(bytes) }
        }
    }

    @Test
    fun `copy of a missing image is not found`() {
        assertThatThrownBy { images.copy(registry.reference("missing:v1"), registry.reference("dst:v1")) }.isInstanceOf(NotFoundException::class.java)
    }

    // ------------------------------------------------------------------------------------------------------ helpers

    /** Endless zeros. */
    private class ZeroInputStream : InputStream() {
        override fun read(): Int = 0

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            java.util.Arrays.fill(b, off, off + len, 0)
            return len
        }
    }

    private fun manifestOf(image: TestImage) = de.cmdjulian.kirc.model.ImageManifest.parse(image.manifestBytes())

    companion object {
        /** Sends a bit of a body and then waits until the client goes away (or the server stops), counting down [aborted]. */
        fun hang(exchange: com.sun.net.httpserver.HttpExchange, aborted: CountDownLatch) {
            try {
                if (exchange.requestMethod == "PATCH" || exchange.requestMethod == "PUT") {
                    // read until the client aborts the request (its body is far larger than socket buffers)
                    val buffer = ByteArray(64 * 1024)
                    while (exchange.requestBody.read(buffer) >= 0) {
                        // discard
                    }
                    aborted.countDown()
                } else {
                    exchange.sendResponseHeaders(200, 10L * 1024 * 1024)
                    val out = exchange.responseBody
                    while (true) {
                        out.write(ByteArray(1024))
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

            fun read(exchange: com.sun.net.httpserver.HttpExchange) {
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
        fun dribble(exchange: com.sun.net.httpserver.HttpExchange, size: Long, aborted: CountDownLatch) {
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
