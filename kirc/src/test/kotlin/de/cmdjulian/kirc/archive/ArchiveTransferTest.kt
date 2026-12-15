package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.ArchiveException
import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.RecordedProgress
import de.cmdjulian.kirc.image.StoredManifest
import de.cmdjulian.kirc.image.TestImage
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.image.TransferOption
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RelativeReference
import de.cmdjulian.kirc.model.RootFs
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldEndWith
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContainDuplicates
import io.kotest.matchers.collections.shouldStartWith
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.ints.shouldBeZero
import io.kotest.matchers.longs.shouldBeZero
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** Import (archive to registry) and export (registry to archive) against a [FakeRegistry]. */
@Timeout(60)
class ArchiveTransferTest {
    private val registry = FakeRegistry()
    private val client: RegistryClient = registry.client()
    private val images = client.images()

    @AfterEach
    fun close() {
        client.close()
        registry.close()
        withClue("transfer threads left") { Transfers.alive.get().shouldBeZero() }
    }

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")

    private fun file(
        dir: Path,
        entries: Map<String, ByteArray>,
        compression: Compression = Compression.NONE,
        shuffle: Random? = null,
    ): Path = Files.write(Files.createTempFile(dir, "archive", ".tar"), ArchiveBuilder.tar(entries, compression, shuffle))

    private fun pushedManifest(repository: String, digest: Digest): StoredManifest = registry.manifest(repository, digest.toString())!!

    private fun configOf(image: TestImage): ImageConfig =
        ImageConfig.parse(image.blobs.getValue(ImageManifest.parse(image.manifestBytes()).config.digest))

    /** Checks that every layer of the image manifest [digest] in [repository] unpacks to the diff ids of its config. */
    private fun assertLayersMatchDiffIds(repository: String, digest: Digest) {
        (val configDescriptor = config, val layers) = ImageManifest.parse(pushedManifest(repository, digest).bytes)
        val config = ImageConfig.parse(registry.blob(repository, configDescriptor.digest)!!)
        layers.map { (val layerDigest = digest, val mediaType) ->
            val bytes = registry.blob(repository, layerDigest)!!
            Compression.sniff(bytes) shouldBe Compression.ofLayer(mediaType)
            Digest.of(ArchiveBuilder.decompress(bytes))
        } shouldBe config.rootfs.diffIds
    }

    // ------------------------------------------------------------------------------------------------------- import

    @Test
    fun `legacy docker save - uncompressed layers are gzipped like docker push, deterministically`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = true)
        val archive = file(dir, ArchiveBuilder.legacy(Saved(image, "app:v1")))
        (val listener, val events) = events()

        val pushed = images.push(registry.reference("app:v1"), archive, TransferOption.progress(listener))

        (val mediaType, val bytes) = registry.manifest("app", "v1")!!
        mediaType shouldBe MediaTypes.DOCKER_MANIFEST
        Digest.of(bytes) shouldBe pushed.digest
        (val config, val layers) = ImageManifest.parse(bytes)
        config.digest shouldBe ImageManifest.parse(image.manifestBytes()).config.digest
        layers.map { it.mediaType }.shouldContainOnly(MediaTypes.DOCKER_LAYER_GZIP)
        assertLayersMatchDiffIds("app", pushed.digest)
        pushed.blobs.map { it.digest } shouldContainExactlyInAnyOrder listOf(config.digest) + layers.map { it.digest }
        pushed.manifests.single().digest shouldBe pushed.digest
        events.filter { it.kind == ProgressEvent.Kind.COMPLETED } shouldHaveSize 3
        // progress of a layer compressed while it is pushed counts the uncompressed layer.tar read for it
        val diffIds = configOf(image).rootfs.diffIds
        for (diffId in diffIds) {
            val layerEvents = events.filter { it.descriptor.digest == diffId }
            val kinds = layerEvents.map { it.kind }
            kinds shouldStartWith ProgressEvent.Kind.QUEUED
            kinds shouldEndWith ProgressEvent.Kind.COMPLETED
            layerEvents.filter { it.kind == ProgressEvent.Kind.PROGRESS }.maxOf { it.bytes } shouldBe layerEvents.last().total
            layerEvents.last().bytes shouldBe layerEvents.last().total
        }

        // the same archive gives the same digest, also compressed and shuffled
        val again =
            images.push(
                registry.reference("again:v1"),
                file(dir, ArchiveBuilder.legacy(Saved(image, "app:v1")), Compression.GZIP, Random(1)),
            )
        again.digest shouldBe pushed.digest
    }

    @Test
    fun `layerCompression zstd gives an OCI manifest, none pushes the layers as they are`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = true)
        val archive = file(dir, ArchiveBuilder.legacy(Saved(image, "app:v1")))

        val zstd = images.push(registry.reference("zstd:v1"), archive, Compression.ZSTD)
        (val zstdType = mediaType, val zstdBytes = bytes) = registry.manifest("zstd", "v1")!!
        zstdType shouldBe MediaTypes.OCI_MANIFEST
        ImageManifest.parse(zstdBytes).config.mediaType shouldBe MediaTypes.OCI_CONFIG
        ImageManifest.parse(zstdBytes).layers.map { it.mediaType }.shouldContainOnly(MediaTypes.OCI_LAYER_TAR_ZSTD)
        assertLayersMatchDiffIds("zstd", zstd.digest)

        val none = images.push(registry.reference("none:v1"), archive, Compression.NONE)
        val generated = ImageArchive.open(archive).use { it.metadata().manifest }
        none.digest shouldBe generated.digest
        ImageManifest.parse(registry.manifest("none", "v1")!!.bytes).layers.map { it.mediaType }.shouldContainOnly(
            MediaTypes.DOCKER_LAYER_TAR,
        )
        assertLayersMatchDiffIds("none", none.digest)
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `on-the-fly compression pushes two zstd or one gzip layer at once, else the parallelism`(
        compression: Compression,
        @TempDir dir: Path,
    ) {
        val layers = (1..6).map { ImageBuilder.layer("layer-$it", Compression.NONE) }
        val archive = file(dir, ArchiveBuilder.docker25(Saved(ImageBuilder.image(amd64, layers = layers), "app:v1")))
        // slow uploads, so the transfers overlap
        registry.upload = { _, _ ->
            Thread.sleep(100)
            false
        }
        // blobs between STARTED and their end; EXISTED and MOUNTED also come without a STARTED
        val running = ConcurrentHashMap.newKeySet<Digest>()
        val maxRunning = AtomicInteger()
        val listener = ProgressListener { event ->
            val digest = event.descriptor.digest
            when (event.kind) {
                ProgressEvent.Kind.STARTED -> synchronized(running) {
                    running.add(digest)
                    maxRunning.accumulateAndGet(running.size, ::maxOf)
                }

                ProgressEvent.Kind.COMPLETED, ProgressEvent.Kind.EXISTED, ProgressEvent.Kind.MOUNTED -> synchronized(running) {
                    running.remove(digest)
                }

                else -> Unit
            }
        }

        images.push(registry.reference("app:v1"), archive, TransferOption.parallelism(6), compression, TransferOption.progress(listener))

        when (compression) {
            Compression.ZSTD -> maxRunning.get() shouldBe MAX_ZSTD_ENCODERS
            Compression.GZIP -> maxRunning.get() shouldBe MAX_GZIP_ENCODERS
            Compression.NONE -> maxRunning.get() shouldBeGreaterThan MAX_ZSTD_ENCODERS
        }

        // a .tar.zst leaves its decoder's buffers behind: its layers are compressed with zstd one at a time
        if (compression == Compression.ZSTD) {
            val zstdArchive = file(dir, ArchiveBuilder.docker25(Saved(ImageBuilder.image(amd64, layers = layers), "app:v1")), compression)
            maxRunning.set(0)
            images.push(
                registry.reference("app:v2"),
                zstdArchive,
                TransferOption.parallelism(6),
                compression,
                TransferOption.progress(listener),
            )
            maxRunning.get() shouldBe 1
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `OCI and Docker 25 archives with compressed layers are pushed byte-exact`(compression: Compression, @TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        for ([name, entries] in listOf(
            "oci" to ArchiveBuilder.oci(Saved(image, "multi:v1")),
            "docker25" to ArchiveBuilder.docker25(Saved(image, "multi:v1")),
        )) {
            (val listener, val events) = events()
            val pushed =
                images.push(registry.reference("$name:v1"), file(dir, entries, compression, Random(2)), TransferOption.progress(listener))
            pushed.digest shouldBe image.digest
            registry.manifest(name, "v1")!!.bytes shouldBe image.manifestBytes()
            image.blobs.forEach { [digest, bytes] -> registry.blob(name, digest) shouldBe bytes }
            // every blob is started and completed once, also from a compressed archive (read from its spool in parallel)
            val started = events.filter { it.kind == ProgressEvent.Kind.STARTED }.map { it.descriptor.digest }
            val completed = events.filter { it.kind == ProgressEvent.Kind.COMPLETED }.map { it.descriptor.digest }
            started.shouldContainExactlyInAnyOrder(completed)
        }
    }

    @Test
    fun `an index with uncompressed layers is rebuilt, attestations follow their images`(@TempDir dir: Path) {
        val platforms =
            listOf(amd64, arm64).map {
                ImageBuilder.image(
                    it,
                    layers = listOf(ImageBuilder.layer("base", Compression.NONE), ImageBuilder.layer(it.format(), Compression.NONE)),
                )
            }
        val image = ImageBuilder.index(platforms + platforms.map { ImageBuilder.attestation(it) })
        val archive = file(dir, ArchiveBuilder.docker25(Saved(image, "multi:v1")), Compression.ZSTD)

        val pushed = images.push(registry.reference("multi:v1"), archive)

        val index = ImageIndex.parse(registry.manifest("multi", "v1")!!.bytes)
        pushed.digest shouldNotBe image.digest
        val manifests = index.manifests.filter { !it.isAttestation }
        manifests.map { it.platform }.shouldContainExactly(amd64, arm64)
        manifests.forEach { entry ->
            ImageManifest.parse(pushedManifest("multi", entry.digest).bytes).layers.map {
                it.mediaType
            }.shouldContainOnly(MediaTypes.OCI_LAYER_TAR_GZIP)
            assertLayersMatchDiffIds("multi", entry.digest)
        }
        val attestations = index.manifests.filter { it.isAttestation }
        attestations.map { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] } shouldContainExactly manifests.map { it.digest.toString() }
        pushed.manifests.map { it.digest } shouldContainAll index.manifests.map { it.digest }

        // and it pulls like any image
        val pulled = images.pull(registry.reference("multi:v1"), dir.resolve("pulled"), PlatformFilter.single(arm64))
        pulled.digest shouldBe manifests[1].digest
    }

    @Test
    fun `layers that do not match their diff ids are not pushed`(@TempDir dir: Path) {
        for (compression in Compression.entries) {
            val good = ImageBuilder.layer("good", compression)
            val lying = TestLayer(good.bytes, ImageBuilder.layer("other").diffId, good.mediaType, good.tar)
            val image = ImageBuilder.image(amd64, layers = listOf(lying))
            val archive = file(dir, ArchiveBuilder.oci(Saved(image, "app:v1")))
            val repository = "lying-${compression.name.lowercase()}"
            // an uncompressed layer is its diff id, so it is always checked; a compressed one only when asked to
            shouldThrow<DigestMismatchException> {
                ImageArchive.open(archive, ArchiveOption.VERIFY_DIFF_IDS).use {
                    images.push(registry.reference("$repository:v1"), it.source())
                }
            }
            registry.manifest(repository, "v1").shouldBeNull()
            registry.blobs(repository).shouldBeEmpty()

            if (compression == Compression.NONE) {
                shouldThrow<DigestMismatchException> { images.push(registry.reference("$repository:v2"), archive) }
                registry.manifest(repository, "v2").shouldBeNull()
            } else {
                // by default, like skopeo, a compressed layer is pushed: its digest is right, only the diff id is wrong
                images.push(registry.reference("$repository:v2"), archive)
                registry.manifest(repository, "v2").shouldNotBeNull()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `a docker save of the containerd image store with missing platforms is pushed like docker push`(
        compression: Compression,
        @TempDir dir: Path,
    ) {
        val platforms =
            listOf(amd64, arm64).map {
                ImageBuilder.image(it, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer(it.format())))
            }
        val attestations = platforms.map { ImageBuilder.attestation(it) }
        val index = ImageBuilder.index(platforms + attestations)
        val entries =
            ArchiveBuilder.partial(
                ArchiveBuilder.docker25(Saved(index, "app:v1")),
                listOf(platforms[1]) + attestations,
                listOf(platforms[0]),
            )

        // only the platform it has, its manifest unchanged
        val pushed = images.push(registry.reference("app:v1"), file(dir, entries, compression))
        pushed.digest shouldBe platforms[0].digest
        registry.manifest("app", "v1")!!.bytes shouldBe platforms[0].manifestBytes()
        platforms[0].blobs.forEach { [digest, bytes] -> registry.blob("app", digest) shouldBe bytes }

        // a platform filter that the archive cannot serve
        shouldThrow<PlatformNotFoundException> {
            images.push(registry.reference("arm:v1"), file(dir, entries, compression), PlatformFilter.single(arm64))
        }
    }

    @Test
    fun `a tampered uncompressed layer fails the push while it is compressed, nothing is tagged`(@TempDir dir: Path) {
        val image =
            ImageBuilder.image(
                amd64,
                layers = listOf(
                    ImageBuilder.layer("base", Compression.NONE),
                    ImageBuilder.layer(mapOf("big.txt" to "x".repeat(300_000)), MediaTypes.OCI_LAYER_TAR, Compression.NONE),
                ),
            )
        val legacy = ArchiveBuilder.legacy(Saved(image, "app:v1"))
        val docker25 = ArchiveBuilder.docker25(Saved(image, "app:v1"))
        fun tamper(entries: LinkedHashMap<String, ByteArray>, name: String) = entries.apply {
            put(name, getValue(name).copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
        }
        val big = ImageManifest.parse(image.manifestBytes()).layers.maxBy { it.size }
        val tampered = mapOf(
            "legacy" to tamper(legacy, legacy.keys.filter { it.endsWith("/layer.tar") }.maxBy { legacy.getValue(it).size }),
            "docker25" to tamper(docker25, ArchiveBuilder.blob(big.digest)),
        )
        for ([format, entries] in tampered) {
            for (archiveCompression in listOf(Compression.NONE, Compression.GZIP)) {
                val archive = file(dir, entries, archiveCompression)
                for (layerCompression in Compression.entries) {
                    val repository = "tampered-$format-${archiveCompression.name.lowercase()}-${layerCompression.name.lowercase()}"
                    withClue(repository) {
                        shouldThrow<DigestMismatchException> {
                            images.push(registry.reference("$repository:v1"), archive, layerCompression)
                        }
                    }
                    withClue(repository) { registry.manifests(repository).shouldBeEmpty() }
                }
            }
        }
    }

    @Test
    fun `a chunked push of a compressed archive uploads every layer in chunks`(@TempDir dir: Path) {
        val layers = (1..2).map { i ->
            val tar = Random(i).nextBytes(2 shl 20)
            TestLayer(ArchiveBuilder.compress(tar, Compression.GZIP), Digest.of(tar), MediaTypes.OCI_LAYER_TAR_GZIP)
        }
        val image = ImageBuilder.image(amd64, layers = layers)
        val archive = file(dir, ArchiveBuilder.oci(Saved(image, "app:v1")), Compression.GZIP)
        val patches = AtomicInteger()
        registry.upload = { _, exchange ->
            if (exchange.requestMethod == "PATCH") patches.incrementAndGet()
            false
        }
        registry.client { chunkSize(256L * 1024) }.use { chunked ->
            ImageArchive.open(archive).use { opened ->
                chunked.images().push(registry.reference("app:v1"), opened.source()).digest shouldBe image.digest
            }
        }
        patches.get() shouldBeGreaterThanOrEqualTo 16
        image.blobs.forEach { [digest, bytes] -> registry.blob("app", digest) shouldBe bytes }

        // and streamed uploads
        ImageArchive.open(archive).use { opened ->
            images.push(registry.reference("streamed:v1"), opened.source()).digest shouldBe image.digest
        }
    }

    @Test
    fun `a layer whose zstd window exceeds the limit is refused by verify and push`(@TempDir dir: Path) {
        val tar = ImageBuilder.layer("window", Compression.NONE).bytes
        val layer = TestLayer(ArchiveBuilder.zstdFrame(tar, 22), Digest.of(tar), MediaTypes.OCI_LAYER_TAR_ZSTD)
        val archive = file(dir, ArchiveBuilder.oci(Saved(ImageBuilder.image(amd64, layers = listOf(layer)), "app:v1")))
        ImageArchive.open(archive).use { it.verify() }
        val limited = ArchiveOption.maxZstdWindow(1L shl 20)
        ImageArchive.open(archive, limited).use { opened ->
            shouldThrow<CorruptArchiveException> { opened.verify() }.message shouldContain "window"
            // the push decompresses the layer only to check its diff id, which it does when asked to
            images.push(registry.reference("unchecked:v1"), opened.source())
        }
        ImageArchive.open(archive, limited, ArchiveOption.VERIFY_DIFF_IDS).use { opened ->
            val pushed =
                shouldThrow<CorruptArchiveException> { images.push(registry.reference("app:v1"), opened.source()) }
            pushed.message shouldContain "window"
        }
        registry.manifest("app", "v1").shouldBeNull()
    }

    @Test
    fun `push of a path takes archives, layout directories and the saved name`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val name = "${registry.registry.value}/saved/app:v1"
        val archive = file(dir, ArchiveBuilder.docker25(Saved(image, name)))
        images.push(archive).reference.toString() shouldBe name
        registry.manifest("saved/app", "v1")!!.bytes shouldBe image.manifestBytes()

        images.push(registry.reference("layout:v1"), image.writeLayout(dir.resolve("layout"))).digest shouldBe image.digest
        images.push(registry.reference("archive:v1"), archive).digest shouldBe image.digest

        val untagged = file(dir, ArchiveBuilder.oci(Saved(image, null)))
        shouldThrow<IllegalArgumentException> { images.push(untagged) }.message shouldContain "repository tag"

        // several images: choose one
        val two = ImageBuilder.image(arm64)
        ImageArchive.open(file(dir, ArchiveBuilder.legacy(Saved(image, "one:v1"), Saved(two, "two:v1")))).use { archive2 ->
            shouldThrow<ArchiveException> { images.push(registry.reference("x:v1"), archive2.source()) }
            val pushed = images.push(registry.reference("two:v1"), archive2.image("two:v1").source())
            ImageManifest.parse(registry.manifest("two", "v1")!!.bytes).config.digest shouldBe
                ImageManifest.parse(two.manifestBytes()).config.digest
            pushed.root.platform shouldBe arm64
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `interrupting an archive push stops it`(compression: Compression, @TempDir dir: Path) {
        val layers = (1..3).map { i ->
            val tar = Random(i).nextBytes(4 * 1024 * 1024)
            TestLayer(tar, Digest.of(tar), MediaTypes.OCI_LAYER_TAR)
        }
        val archive = file(dir, ArchiveBuilder.docker25(Saved(ImageBuilder.image(amd64, layers = layers), "app:v1")), compression)
        registry.upload = { _, exchange ->
            if (exchange.requestMethod == "PATCH") {
                try {
                    val buffer = ByteArray(16 * 1024)
                    while (exchange.requestBody.read(buffer) >= 0) Thread.sleep(5)
                } catch (_: IOException) {
                    // the client aborted the upload
                } finally {
                    exchange.close()
                }
            }
            exchange.requestMethod == "PATCH"
        }
        (val listener, val events) = events()
        val failure = AtomicReference<Throwable>()
        ImageArchive.open(archive).use { opened ->
            val caller = Thread.ofVirtual().start {
                try {
                    images.push(registry.reference("app:v1"), opened.source(), TransferOption.progress(listener))
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            val deadline = System.nanoTime() + 20_000_000_000
            while (events.none { it.kind == ProgressEvent.Kind.PROGRESS }) {
                check(System.nanoTime() < deadline) { "no upload started" }
                Thread.sleep(10)
            }
            caller.interrupt()
            withClue("the push stopped") { caller.join(Duration.ofSeconds(10)).shouldBeTrue() }
        }
        failure.get().shouldBeInstanceOf<InterruptedException>()
        registry.manifest("app", "v1").shouldBeNull()
    }

    // ------------------------------------------------------------------------------------------------------- export

    private fun export(references: List<String>, options: Array<ExportOption>): ByteArray =
        ByteArrayOutputStream().also { out -> images.export(references.map { registry.reference(it) }, out, *options) }.toByteArray()

    private fun names(archive: ByteArray): List<String> {
        val result = ArrayList<String>()
        val decompressed = Compression.sniff(archive).decompress(ByteArrayInputStream(archive), Compression.DEFAULT_MAX_ZSTD_WINDOW)
        TarArchiveInputStream(decompressed).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                entry.modTime.time.shouldBeZero()
                entry.longUserId.shouldBeZero()
                result += entry.name
            }
        }
        return result
    }

    private fun options(
        format: ArchiveFormat,
        compression: Compression = Compression.NONE,
        platforms: PlatformFilter = PlatformFilter.single(amd64),
    ) = arrayOf(format, compression, platforms)

    @Test
    fun `Docker 25 export has the layout docker save writes`() {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app", Compression.ZSTD)))
        registry.put("app", image, "v1")
        (val listener, val events) = events()

        val bytes =
            ByteArrayOutputStream().also {
                images.export(registry.reference("app:v1"), it, PlatformFilter.single(amd64), TransferOption.progress(listener))
            }.toByteArray()

        (val config, val layers) = ImageManifest.parse(image.manifestBytes())
        val blobs = listOf(image.digest, config.digest) + layers.map { it.digest }
        names(bytes) shouldContainExactly
            listOf("oci-layout", "index.json", "manifest.json", "repositories", "blobs/", "blobs/sha256/") +
            blobs.map { ArchiveBuilder.blob(it) }
        val entries = untar(bytes)
        (val digest, val annotations) = ImageIndex.parse(entries.getValue("index.json")).manifests.single()
        digest shouldBe image.digest
        annotations.shouldContain(Annotations.CONTAINERD_IMAGE_NAME, registry.reference("app:v1").toString()).shouldContain(
            Annotations.REF_NAME,
            "v1",
        )
        val manifestJson = ArchiveJson.manifest(entries.getValue("manifest.json"), "test").single()
        manifestJson.config shouldBe ArchiveBuilder.blob(config.digest)
        manifestJson.repoTags.shouldContainExactly("${registry.registry.value}/app:v1")
        manifestJson.layers shouldContainExactly layers.map { ArchiveBuilder.blob(it.digest) }
        manifestJson.layerSources!!.keys.toList() shouldContainExactly configOf(image).rootfs.diffIds
        ArchiveJson.repositories(entries.getValue("repositories"), "test").shouldContain(
            "${registry.registry.value}/app",
            mapOf("v1" to layers.last().digest.hex),
        )
        blobs.forEach { entries.getValue(ArchiveBuilder.blob(it)) shouldBe (image.manifests[it]?.bytes ?: image.blobs.getValue(it)) }
        events.filter { it.kind == ProgressEvent.Kind.COMPLETED }.map { it.descriptor.digest } shouldContainExactlyInAnyOrder blobs.drop(1)
    }

    @Test
    fun `OCI and legacy export layouts`() {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = true)
        registry.put("app", image, "v1")
        (val config, val layers) = ImageManifest.parse(image.manifestBytes())

        val oci = export(listOf("app:v1"), options(ArchiveFormat.OCI))
        names(oci) shouldContainExactly
            listOf("oci-layout", "index.json", "blobs/", "blobs/sha256/") +
            (listOf(image.digest, config.digest) + layers.map { it.digest }).map { ArchiveBuilder.blob(it) }

        val legacy = export(listOf("app:v1"), options(ArchiveFormat.LEGACY))
        val layerFiles = layers.flatMap { listOf("${it.digest.hex}/", "${it.digest.hex}/layer.tar") }
        names(legacy) shouldContainExactly listOf("manifest.json", "repositories", "${config.digest.hex}.json") + layerFiles
        val entry = ArchiveJson.manifest(untar(legacy).getValue("manifest.json"), "test").single()
        entry.config shouldBe "${config.digest.hex}.json"
        entry.layers shouldContainExactly layers.map { "${it.digest.hex}/layer.tar" }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ArchiveFormat::class)
    fun `export is deterministic in every compression and imports back to the same digest`(format: ArchiveFormat, @TempDir dir: Path) {
        val image =
            ImageBuilder.image(
                amd64,
                layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("zstd", Compression.ZSTD)),
                docker = format == ArchiveFormat.LEGACY,
            )
        registry.put("app", image, "v1")
        for (compression in Compression.entries) {
            val opts = options(format, compression) + TransferOption.parallelism(1)
            val bytes = export(listOf("app:v1"), opts)
            export(listOf("app:v1"), opts) shouldBe bytes
            Compression.sniff(bytes) shouldBe compression

            val path = Files.write(dir.resolve("app-$format-$compression.tar"), bytes)
            ImageArchive.open(path).use { archive ->
                archive.format shouldBe format
                archive.repoTags().shouldContainExactly("${registry.registry.value}/app:v1")
                archive.verify()
                val pushed = images.push(registry.reference("copy-${compression.name.lowercase()}:v1"), archive.source())
                if (format == ArchiveFormat.LEGACY) {
                    // no manifest in a legacy archive: the generated one has the same layers and config
                    (val originalLayers = layers, val originalConfig = config) = ImageManifest.parse(image.manifestBytes())
                    (val generatedLayers = layers, val generatedConfig = config) =
                        ImageManifest.parse(registry.manifest("copy-${compression.name.lowercase()}", "v1")!!.bytes)
                    generatedLayers.map { it.digest } shouldBe originalLayers.map { it.digest }
                    generatedConfig.digest shouldBe originalConfig.digest
                } else {
                    pushed.digest shouldBe image.digest
                }
            }
        }
    }

    @Test
    fun `several images share their blobs, all platforms keep the index`(@TempDir dir: Path) {
        val base = ImageBuilder.layer("base")
        val one = ImageBuilder.image(amd64, layers = listOf(base, ImageBuilder.layer("one")))
        val two = ImageBuilder.image(amd64, layers = listOf(base, ImageBuilder.layer("two")))
        registry.put("one", one, "v1")
        registry.put("two", two, "v1")
        registry.put("multi", ImageBuilder.multiPlatform(), "v1")

        val bytes = export(listOf("one:v1", "two:v1", "one:v1"), options(ArchiveFormat.DOCKER_25))
        val names = names(bytes)
        names.shouldNotContainDuplicates()
        names shouldContain ArchiveBuilder.blob(Digest.of(base.bytes))
        ImageArchive.open(Files.write(dir.resolve("two.tar"), bytes)).use { archive ->
            archive.images() shouldHaveSize 2
            archive.image("${registry.registry.value}/two:v1").metadata().manifest.digest shouldBe two.digest
        }

        val multi = ImageBuilder.multiPlatform()
        val all = export(listOf("multi:v1"), options(ArchiveFormat.DOCKER_25, platforms = PlatformFilter.all()))
        ImageArchive.open(Files.write(dir.resolve("multi.tar"), all)).use { archive ->
            archive.image().root.digest shouldBe multi.digest
            archive.metadata(arm64).platform shouldBe arm64
            archive.verify()
        }
        val manifestJson = ArchiveJson.manifest(untar(all).getValue("manifest.json"), "test")
        manifestJson shouldHaveSize 3
        manifestJson.count { it.repoTags != null } shouldBe 1
        val legacy = export(listOf("multi:v1"), options(ArchiveFormat.LEGACY, platforms = PlatformFilter.all()))
        ImageArchive.open(Files.write(dir.resolve("legacy.tar"), legacy)).use { archive ->
            archive.images().map { it.metadata().platform }.shouldContainExactly(amd64, arm64, Platform("linux", "arm", "v7"))
        }
    }

    @Test
    fun `a corrupt blob fails the export, a path export leaves no file`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single().digest
        registry.blobs("app")[layer] = registry.blob("app", layer)!!.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        val target = dir.resolve("app.tar")
        shouldThrow<DigestMismatchException> { images.export(registry.reference("app:v1"), target) }
        Files.list(dir).use { it.toList() }.shouldBeEmpty()

        registry.put("ok", ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("ok"))), "v1")
        images.export(registry.reference("ok:v1"), target, *options(ArchiveFormat.OCI, Compression.GZIP))
        ImageArchive.open(target).use { it.compression shouldBe Compression.GZIP }
    }

    @Test
    fun `interrupting an export stops it, a path export leaves no file`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer(mapOf("big.txt" to "y".repeat(200_000)))))
        registry.put("app", image, "v1")
        (val layerDigest = digest, val layerSize = size) = ImageManifest.parse(image.manifestBytes()).layers.single()
        val release = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layerDigest) {
                // half of the layer, then nothing until the test ends
                exchange.sendResponseHeaders(200, layerSize)
                exchange.responseBody.write(registry.blob("app", digest)!!, 0, (layerSize / 2).toInt())
                exchange.responseBody.flush()
                release.await(20, TimeUnit.SECONDS)
                exchange.close()
            }
            digest == layerDigest
        }
        val target = Files.createDirectories(dir.resolve("out")).resolve("app.tar")
        try {
            for (toPath in listOf(true, false)) {
                val started = CountDownLatch(1)
                val options =
                    TransferOption.progress {
                        if (it.kind == ProgressEvent.Kind.STARTED && it.descriptor.digest == layerDigest) started.countDown()
                    }
                val failure = AtomicReference<Throwable>()
                val caller = Thread.ofVirtual().start {
                    try {
                        if (toPath) {
                            images.export(registry.reference("app:v1"), target, options)
                        } else {
                            images.export(
                                registry.reference("app:v1"),
                                ByteArrayOutputStream(),
                                options,
                            )
                        }
                    } catch (e: Throwable) {
                        failure.set(e)
                    }
                }
                withClue("the layer download started") { started.await(10, TimeUnit.SECONDS).shouldBeTrue() }
                caller.interrupt()
                withClue("the export stopped") { caller.join(Duration.ofSeconds(10)).shouldBeTrue() }
                withClue("to a path: $toPath") { failure.get().shouldBeInstanceOf<InterruptedException>() }
            }
            withClue("no partial file") { Files.list(target.parent).use { it.toList() }.shouldBeEmpty() }
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a reference by digest is exported without tags`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val byDigest = registry.reference("app@${image.digest}")
        for (format in ArchiveFormat.entries) {
            val bytes = ByteArrayOutputStream().also { images.export(byDigest, it, *options(format)) }.toByteArray()
            val entries = untar(bytes)
            if (format != ArchiveFormat.OCI) {
                ArchiveJson.manifest(entries.getValue("manifest.json"), "test").single().repoTags.shouldBeNull()
                ArchiveJson.repositories(entries.getValue("repositories"), "test").shouldBeEmpty()
            }
            if (format != ArchiveFormat.LEGACY) {
                val entry = ImageIndex.parse(entries.getValue("index.json")).manifests.single()
                entry.annotations.shouldContain(Annotations.CONTAINERD_IMAGE_NAME, byDigest.toString()) shouldNotContainKey
                    Annotations.REF_NAME
            }
            ImageArchive.open(Files.write(dir.resolve("$format.tar"), bytes)).use { archive ->
                archive.repoTags().shouldBeEmpty()
                val pushed = images.push(registry.reference("copy-${format.name.lowercase()}:v1"), archive.source())
                if (format != ArchiveFormat.LEGACY) pushed.digest shouldBe image.digest
            }
        }
    }

    @Test
    fun `long paths - sha512 blobs - are written as PAX headers and read back`(@TempDir dir: Path) {
        val tar = ImageBuilder.layer("sha512", Compression.NONE).bytes
        val gz = ArchiveBuilder.compress(tar, Compression.GZIP)
        val layerDigest = Digest.compute(ByteArrayInputStream(gz), Digest.Algorithm.SHA512)
        val rootfs = RootFs(diffIds = listOf(Digest.of(tar)))
        val config = ImageConfig(architecture = "amd64", os = "linux", rootfs = rootfs).encode()
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
            listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, layerDigest, gz.size.toLong())),
        ).encode()
        registry.blobs("long")[Digest.of(config)] = config
        registry.blobs("long")[layerDigest] = gz
        registry.manifests("long")["v1"] = StoredManifest(MediaTypes.OCI_MANIFEST, manifest)
        registry.manifests("long")[Digest.of(manifest).toString()] = StoredManifest(MediaTypes.OCI_MANIFEST, manifest)

        for (format in ArchiveFormat.entries) {
            val bytes =
                ByteArrayOutputStream().also { images.export(registry.reference("long:v1"), it, *options(format)) }.toByteArray()
            val longName = if (format == ArchiveFormat.LEGACY) "${layerDigest.hex}/layer.tar" else "blobs/sha512/${layerDigest.hex}"
            longName.length shouldBeGreaterThan 100
            names(bytes) shouldContain longName
            for (compression in listOf(Compression.NONE, Compression.GZIP)) {
                val file = Files.write(dir.resolve("$format-$compression.tar"), ArchiveBuilder.compress(bytes, compression))
                ImageArchive.open(file).use { archive ->
                    archive.verify()
                    archive.metadata().imageManifest.layers.single().digest shouldBe layerDigest
                    images.push(registry.reference("long-copy:${format.name.lowercase()}"), archive.source())
                }
            }
            registry.blob("long-copy", layerDigest) shouldBe gz
        }
    }

    @Test
    fun `ExportOption savedAs rewrites RepoTags and index annotations while pulling from source`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val sourceRef = registry.reference("team/src:1.0")
        registry.put("team/src", image, "1.0")

        val relFile = dir.resolve("rel.tar")
        val relResult = images.export(sourceRef, relFile, ExportOption.savedAs(RelativeReference.parse("environment/x:latest")))
        relResult.reference shouldBe sourceRef
        ImageArchive.open(relFile).use { archive ->
            archive.repoTags() shouldBe listOf("environment/x:latest")
            val index = ImageIndex.parse(untar(Files.readAllBytes(relFile)).getValue("index.json"))
            val entry = index.manifests.single()
            entry.annotations[Annotations.CONTAINERD_IMAGE_NAME] shouldBe "docker.io/environment/x:latest"
            entry.annotations[Annotations.REF_NAME] shouldBe "latest"
        }

        val qualFile = dir.resolve("qual.tar")
        val savedOpt = ExportOption.savedAs(ImageReference.parse("docker.io/library/ubuntu:24.04"))
        savedOpt.toString() shouldContain "docker.io/library/ubuntu:24.04"
        images.export(
            sourceRef,
            qualFile,
            savedOpt,
        )
        ImageArchive.open(qualFile).use { archive ->
            archive.repoTags() shouldBe listOf("ubuntu:24.04")
            val index = ImageIndex.parse(untar(Files.readAllBytes(qualFile)).getValue("index.json"))
            index.manifests.single().annotations[Annotations.CONTAINERD_IMAGE_NAME] shouldBe "docker.io/library/ubuntu:24.04"
        }

        val digestOnlyFile = dir.resolve("digest-only.tar")
        images.export(
            sourceRef,
            digestOnlyFile,
            ExportOption.savedAs(RelativeReference.parse("local/only")),
        )
        ImageArchive.open(digestOnlyFile).use { archive ->
            // like docker save local/only: the tag defaults to latest
            archive.repoTags() shouldBe listOf("local/only:latest")
        }

        // one component: familiar in RepoTags, filed under library/ in index.json, like docker save of a local image
        val singleFile = dir.resolve("single.tar")
        images.export(sourceRef, singleFile, ExportOption.savedAs(RelativeReference.parse("app:1")))
        ImageArchive.open(singleFile).use { archive -> archive.repoTags() shouldBe listOf("app:1") }
        ImageIndex.parse(untar(Files.readAllBytes(singleFile)).getValue("index.json"))
            .manifests.single().annotations[Annotations.CONTAINERD_IMAGE_NAME] shouldBe "docker.io/library/app:1"

        shouldThrow<IllegalArgumentException> {
            images.export(
                listOf(sourceRef, sourceRef),
                ByteArrayOutputStream(),
                ExportOption.savedAs(RelativeReference.parse("environment/x:latest")),
            )
        }
    }

    @Test
    fun `ImageArchive image throws ArchiveException for multi-image or missing name`(@TempDir dir: Path) {
        val a = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a")))
        val b = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("b")))
        registry.put("a", a, "1")
        registry.put("b", b, "2")
        val multi = dir.resolve("multi.tar")
        images.export(listOf(registry.reference("a:1"), registry.reference("b:2")), multi)

        ImageArchive.open(multi).use { archive ->
            val multiErr = shouldThrow<KircException> { archive.image() }
            multiErr.shouldBeInstanceOf<ArchiveException>()
            multiErr.message shouldContain "holds 2 images"

            val missingErr = shouldThrow<KircException> { archive.image("nope:1") }
            missingErr.shouldBeInstanceOf<ArchiveException>()
            missingErr.message shouldContain "no image named nope:1"
        }
    }

    // -------------------------------------------------------------------------------------------------------- helpers

    private fun untar(archive: ByteArray): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        val decompressed = Compression.sniff(archive).decompress(ByteArrayInputStream(archive), Compression.DEFAULT_MAX_ZSTD_WINDOW)
        TarArchiveInputStream(decompressed).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (entry.isFile) result[entry.name] = tar.readAllBytes()
            }
        }
        return result
    }

    private fun events(): RecordedProgress {
        val events = CopyOnWriteArrayList<ProgressEvent>()
        return RecordedProgress({ events += it }, events)
    }
}
