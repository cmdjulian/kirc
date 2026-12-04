package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ExportOptions
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.PullOptions
import de.cmdjulian.kirc.image.PushOptions
import de.cmdjulian.kirc.image.TestImage
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import java.util.concurrent.atomic.AtomicInteger
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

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
        assertThat(Transfers.alive.get()).describedAs("transfer threads left").isZero()
    }

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")

    private fun file(dir: Path, entries: Map<String, ByteArray>, compression: Compression = Compression.NONE, shuffle: Random? = null): Path =
        Files.write(Files.createTempFile(dir, "archive", ".tar"), ArchiveBuilder.tar(entries, compression, shuffle))

    private fun pushedManifest(repository: String, digest: Digest): Pair<String, ByteArray> = registry.manifest(repository, digest.toString())!!

    private fun configOf(image: TestImage): ImageConfig = ImageConfig.parse(image.blobs.getValue(ImageManifest.parse(image.manifestBytes()).config.digest))

    /** Checks that every layer of the image manifest [digest] in [repository] unpacks to the diff ids of its config. */
    private fun assertLayersMatchDiffIds(repository: String, digest: Digest) {
        val manifest = ImageManifest.parse(pushedManifest(repository, digest).second)
        val config = ImageConfig.parse(registry.blob(repository, manifest.config.digest)!!)
        assertThat(manifest.layers.map { layer ->
            val bytes = registry.blob(repository, layer.digest)!!
            assertThat(Compression.sniff(bytes)).isEqualTo(Compression.ofLayer(layer.mediaType))
            Digest.of(ArchiveBuilder.decompress(bytes))
        }).isEqualTo(config.rootfs.diffIds)
    }

    // ------------------------------------------------------------------------------------------------------- import

    @Test
    fun `legacy docker save - uncompressed layers are gzipped like docker push, deterministically`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = true)
        val archive = file(dir, ArchiveBuilder.legacy(Saved(image, "app:v1")))
        val (listener, events) = events()

        val pushed = images.push(registry.reference("app:v1"), archive, PushOptions.builder().progress(listener).build())

        val (mediaType, bytes) = registry.manifest("app", "v1")!!
        assertThat(mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST)
        assertThat(Digest.of(bytes)).isEqualTo(pushed.digest)
        val manifest = ImageManifest.parse(bytes)
        assertThat(manifest.config.digest).isEqualTo(ImageManifest.parse(image.manifestBytes()).config.digest)
        assertThat(manifest.layers.map { it.mediaType }).containsOnly(MediaTypes.DOCKER_LAYER_GZIP)
        assertLayersMatchDiffIds("app", pushed.digest)
        assertThat(pushed.blobs.map { it.digest }).containsExactlyInAnyOrderElementsOf(listOf(manifest.config.digest) + manifest.layers.map { it.digest })
        assertThat(pushed.manifests.single().digest).isEqualTo(pushed.digest)
        assertThat(events.filter { it.kind == ProgressEvent.Kind.COMPLETED }).hasSize(3)
        // progress of a layer compressed while it is pushed counts the uncompressed layer.tar read for it
        val diffIds = configOf(image).rootfs.diffIds
        for (diffId in diffIds) {
            val layerEvents = events.filter { it.descriptor.digest == diffId }
            assertThat(layerEvents.map { it.kind }).startsWith(ProgressEvent.Kind.STARTED).endsWith(ProgressEvent.Kind.COMPLETED)
            assertThat(layerEvents.filter { it.kind == ProgressEvent.Kind.PROGRESS }.maxOf { it.bytes }).isEqualTo(layerEvents.last().total)
            assertThat(layerEvents.last().bytes).isEqualTo(layerEvents.last().total)
        }

        // the same archive gives the same digest, also compressed and shuffled
        val again = images.push(registry.reference("again:v1"), file(dir, ArchiveBuilder.legacy(Saved(image, "app:v1")), Compression.GZIP, Random(1)))
        assertThat(again.digest).isEqualTo(pushed.digest)
    }

    @Test
    fun `layerCompression zstd gives an OCI manifest, none pushes the layers as they are`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = true)
        val archive = file(dir, ArchiveBuilder.legacy(Saved(image, "app:v1")))

        val zstd = images.push(registry.reference("zstd:v1"), archive, PushOptions.builder().layerCompression(Compression.ZSTD).build())
        val (zstdType, zstdBytes) = registry.manifest("zstd", "v1")!!
        assertThat(zstdType).isEqualTo(MediaTypes.OCI_MANIFEST)
        assertThat(ImageManifest.parse(zstdBytes).config.mediaType).isEqualTo(MediaTypes.OCI_CONFIG)
        assertThat(ImageManifest.parse(zstdBytes).layers.map { it.mediaType }).containsOnly(MediaTypes.OCI_LAYER_TAR_ZSTD)
        assertLayersMatchDiffIds("zstd", zstd.digest)

        val none = images.push(registry.reference("none:v1"), archive, PushOptions.builder().layerCompression(Compression.NONE).build())
        val generated = ImageArchive.open(archive).use { it.metadata().manifest }
        assertThat(none.digest).isEqualTo(generated.digest)
        assertThat(ImageManifest.parse(registry.manifest("none", "v1")!!.second).layers.map { it.mediaType }).containsOnly(MediaTypes.DOCKER_LAYER_TAR)
        assertLayersMatchDiffIds("none", none.digest)
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `at most two layers are compressed with zstd at once, others use the parallelism`(compression: Compression, @TempDir dir: Path) {
        val layers = (1..6).map { ImageBuilder.layer("layer-$it", Compression.NONE) }
        val archive = file(dir, ArchiveBuilder.docker25(Saved(ImageBuilder.image(amd64, layers = layers), "app:v1")))
        // slow uploads, so the transfers overlap
        registry.upload = { _, _ ->
            Thread.sleep(100)
            false
        }
        val running = AtomicInteger()
        val maxRunning = AtomicInteger()
        val listener = ProgressListener { event ->
            when (event.kind) {
                ProgressEvent.Kind.STARTED -> maxRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                ProgressEvent.Kind.COMPLETED, ProgressEvent.Kind.EXISTED, ProgressEvent.Kind.MOUNTED -> running.decrementAndGet()
                else -> Unit
            }
        }

        images.push(registry.reference("app:v1"), archive, PushOptions.builder().parallelism(6).layerCompression(compression).progress(listener).build())

        if (compression == Compression.ZSTD) {
            assertThat(maxRunning.get()).isEqualTo(MAX_ZSTD_ENCODERS)
        } else {
            assertThat(maxRunning.get()).isGreaterThan(MAX_ZSTD_ENCODERS)
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `OCI and Docker 25 archives with compressed layers are pushed byte-exact`(compression: Compression, @TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform()
        for ((name, entries) in listOf("oci" to ArchiveBuilder.oci(Saved(image, "multi:v1")), "docker25" to ArchiveBuilder.docker25(Saved(image, "multi:v1")))) {
            val (listener, events) = events()
            val pushed = images.push(registry.reference("$name:v1"), file(dir, entries, compression, Random(2)), PushOptions.builder().progress(listener).build())
            assertThat(pushed.digest).isEqualTo(image.digest)
            assertThat(registry.manifest(name, "v1")!!.second).isEqualTo(image.manifestBytes())
            image.blobs.forEach { (digest, bytes) -> assertThat(registry.blob(name, digest)).isEqualTo(bytes) }
            if (compression != Compression.NONE) {
                // a compressed archive is read once more, one blob after the other
                val kinds = events.filter { it.kind == ProgressEvent.Kind.STARTED || it.kind == ProgressEvent.Kind.COMPLETED }
                kinds.chunked(2).forEach { pair ->
                    assertThat(pair.map { it.kind }).containsExactly(ProgressEvent.Kind.STARTED, ProgressEvent.Kind.COMPLETED)
                    assertThat(pair[0].descriptor.digest).isEqualTo(pair[1].descriptor.digest)
                }
            }
        }
    }

    @Test
    fun `an index with uncompressed layers is rebuilt, attestations follow their images`(@TempDir dir: Path) {
        val platforms = listOf(amd64, arm64).map { ImageBuilder.image(it, layers = listOf(ImageBuilder.layer("base", Compression.NONE), ImageBuilder.layer(it.format(), Compression.NONE))) }
        val image = ImageBuilder.index(platforms + platforms.map { ImageBuilder.attestation(it) })
        val archive = file(dir, ArchiveBuilder.docker25(Saved(image, "multi:v1")), Compression.ZSTD)

        val pushed = images.push(registry.reference("multi:v1"), archive)

        val index = ImageIndex.parse(registry.manifest("multi", "v1")!!.second)
        assertThat(pushed.digest).isNotEqualTo(image.digest)
        val manifests = index.manifests.filter { !it.isAttestation }
        assertThat(manifests.map { it.platform }).containsExactly(amd64, arm64)
        manifests.forEach { entry ->
            assertThat(ImageManifest.parse(pushedManifest("multi", entry.digest).second).layers.map { it.mediaType }).containsOnly(MediaTypes.OCI_LAYER_TAR_GZIP)
            assertLayersMatchDiffIds("multi", entry.digest)
        }
        val attestations = index.manifests.filter { it.isAttestation }
        assertThat(attestations.map { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] }).containsExactlyElementsOf(manifests.map { it.digest.toString() })
        assertThat(pushed.manifests.map { it.digest }).contains(*index.manifests.map { it.digest }.toTypedArray())

        // and it pulls like any image
        val pulled = images.pull(registry.reference("multi:v1"), dir.resolve("pulled"), PullOptions.builder().platforms(PlatformFilter.single(arm64)).build())
        assertThat(pulled.digest).isEqualTo(manifests[1].digest)
    }

    @Test
    fun `layers that do not match their diff ids are not pushed`(@TempDir dir: Path) {
        for (compression in Compression.entries) {
            val good = ImageBuilder.layer("good", compression)
            val lying = TestLayer(good.bytes, ImageBuilder.layer("other").diffId, good.mediaType, good.tar)
            val image = ImageBuilder.image(amd64, layers = listOf(lying))
            val archive = file(dir, ArchiveBuilder.oci(Saved(image, "app:v1")))
            val repository = "lying-${compression.name.lowercase()}"
            assertThatThrownBy { images.push(registry.reference("$repository:v1"), archive) }.isInstanceOf(DigestMismatchException::class.java)
            assertThat(registry.manifest(repository, "v1")).isNull()
            assertThat(registry.blobs(repository)).isEmpty()

            // without verification a compressed layer is pushed (its digest is right, only the diff id is wrong)
            if (compression != Compression.NONE) {
                ImageArchive.open(archive, ArchiveOptions.builder().verifyDiffIds(false).build()).use { images.push(registry.reference("$repository:v2"), it.source()) }
                assertThat(registry.manifest(repository, "v2")).isNotNull()
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `a docker save of the containerd image store with missing platforms is pushed like docker push`(compression: Compression, @TempDir dir: Path) {
        val platforms = listOf(amd64, arm64).map { ImageBuilder.image(it, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer(it.format()))) }
        val attestations = platforms.map { ImageBuilder.attestation(it) }
        val index = ImageBuilder.index(platforms + attestations)
        val entries = ArchiveBuilder.partial(ArchiveBuilder.docker25(Saved(index, "app:v1")), listOf(platforms[1]) + attestations, listOf(platforms[0]))

        // only the platform it has, its manifest unchanged
        val pushed = images.push(registry.reference("app:v1"), file(dir, entries, compression))
        assertThat(pushed.digest).isEqualTo(platforms[0].digest)
        assertThat(registry.manifest("app", "v1")!!.second).isEqualTo(platforms[0].manifestBytes())
        platforms[0].blobs.forEach { (digest, bytes) -> assertThat(registry.blob("app", digest)).isEqualTo(bytes) }

        // a platform filter that the archive cannot serve
        assertThatThrownBy { images.push(registry.reference("arm:v1"), file(dir, entries, compression), PushOptions.builder().platforms(PlatformFilter.single(arm64)).build()) }
            .isInstanceOf(de.cmdjulian.kirc.PlatformNotFoundException::class.java)
    }

    @Test
    fun `a tampered uncompressed layer fails the push while it is compressed, nothing is tagged`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base", Compression.NONE), ImageBuilder.layer(mapOf("big.txt" to "x".repeat(300_000)), MediaTypes.OCI_LAYER_TAR, Compression.NONE)))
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
        for ((format, entries) in tampered) {
            for (archiveCompression in listOf(Compression.NONE, Compression.GZIP)) {
                val archive = file(dir, entries, archiveCompression)
                for (layerCompression in Compression.entries) {
                    val repository = "tampered-$format-${archiveCompression.name.lowercase()}-${layerCompression.name.lowercase()}"
                    assertThatThrownBy { images.push(registry.reference("$repository:v1"), archive, PushOptions.builder().layerCompression(layerCompression).build()) }
                        .describedAs("$repository").isInstanceOf(DigestMismatchException::class.java)
                    assertThat(registry.manifests(repository)).describedAs(repository).isEmpty()
                }
            }
        }
    }

    @Test
    fun `a chunked push of a compressed archive reads it once more, not once per chunk`(@TempDir dir: Path) {
        val layers = (1..2).map { i ->
            val tar = Random(i).nextBytes(2 shl 20)
            TestLayer(ArchiveBuilder.compress(tar, Compression.GZIP), Digest.of(tar), MediaTypes.OCI_LAYER_TAR_GZIP)
        }
        val image = ImageBuilder.image(amd64, layers = layers)
        val archive = file(dir, ArchiveBuilder.oci(Saved(image, "app:v1")), Compression.GZIP)
        val patches = java.util.concurrent.atomic.AtomicInteger()
        registry.upload = { _, exchange ->
            if (exchange.requestMethod == "PATCH") patches.incrementAndGet()
            false
        }
        registry.client { chunkSize(256L * 1024) }.use { chunked ->
            ImageArchive.open(archive).use { opened ->
                assertThat(chunked.images().push(registry.reference("app:v1"), opened.source()).digest).isEqualTo(image.digest)
                // opening, checking the diff ids, pushing: one pass each
                assertThat(opened.passCount).isEqualTo(3)
            }
        }
        assertThat(patches.get()).isGreaterThanOrEqualTo(16)
        image.blobs.forEach { (digest, bytes) -> assertThat(registry.blob("app", digest)).isEqualTo(bytes) }

        // streamed uploads continue the pass too
        ImageArchive.open(archive).use { opened ->
            assertThat(images.push(registry.reference("streamed:v1"), opened.source()).digest).isEqualTo(image.digest)
            assertThat(opened.passCount).isEqualTo(3)
        }
    }

    @Test
    fun `a layer whose zstd window exceeds the limit is refused by verify and push`(@TempDir dir: Path) {
        val tar = ImageBuilder.layer("window", Compression.NONE).bytes
        val layer = TestLayer(ArchiveBuilder.zstdFrame(tar, 22), Digest.of(tar), MediaTypes.OCI_LAYER_TAR_ZSTD)
        val archive = file(dir, ArchiveBuilder.oci(Saved(ImageBuilder.image(amd64, layers = listOf(layer)), "app:v1")))
        ImageArchive.open(archive).use { it.verify() }
        val limited = ArchiveOptions.builder().maxZstdWindow(1L shl 20).build()
        ImageArchive.open(archive, limited).use { opened ->
            assertThatThrownBy { opened.verify() }.isInstanceOf(de.cmdjulian.kirc.CorruptArchiveException::class.java).hasMessageContaining("window")
            assertThatThrownBy { images.push(registry.reference("app:v1"), opened.source()) }
                .isInstanceOf(de.cmdjulian.kirc.CorruptArchiveException::class.java).hasMessageContaining("window")
        }
        assertThat(registry.manifest("app", "v1")).isNull()
    }

    @Test
    fun `push of a path takes archives, layout directories and the saved name`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val name = "${registry.registry.value}/saved/app:v1"
        val archive = file(dir, ArchiveBuilder.docker25(Saved(image, name)))
        assertThat(images.push(archive).reference.toString()).isEqualTo(name)
        assertThat(registry.manifest("saved/app", "v1")!!.second).isEqualTo(image.manifestBytes())

        assertThat(images.push(registry.reference("layout:v1"), image.writeLayout(dir.resolve("layout"))).digest).isEqualTo(image.digest)
        assertThat(images.push("${registry.registry.value}/archive:v1", archive).digest).isEqualTo(image.digest)

        val untagged = file(dir, ArchiveBuilder.oci(Saved(image, null)))
        assertThatThrownBy { images.push(untagged) }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("repository tag")

        // several images: choose one
        val two = ImageBuilder.image(arm64)
        ImageArchive.open(file(dir, ArchiveBuilder.legacy(Saved(image, "one:v1"), Saved(two, "two:v1")))).use { archive2 ->
            assertThatThrownBy { images.push(registry.reference("x:v1"), archive2.source()) }.isInstanceOf(IllegalArgumentException::class.java)
            val pushed = images.push(registry.reference("two:v1"), archive2.image("two:v1").source())
            assertThat(ImageManifest.parse(registry.manifest("two", "v1")!!.second).config.digest).isEqualTo(ImageManifest.parse(two.manifestBytes()).config.digest)
            assertThat(pushed.root.platform).isEqualTo(arm64)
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
                } catch (_: java.io.IOException) {
                    // the client aborted the upload
                } finally {
                    exchange.close()
                }
            }
            exchange.requestMethod == "PATCH"
        }
        val (listener, events) = events()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        ImageArchive.open(archive).use { opened ->
            val caller = Thread.ofVirtual().start {
                try {
                    images.push(registry.reference("app:v1"), opened.source(), PushOptions.builder().progress(listener).build())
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
            assertThat(caller.join(java.time.Duration.ofSeconds(10))).describedAs("the push stopped").isTrue()
        }
        assertThat(failure.get()).isInstanceOf(InterruptedException::class.java)
        assertThat(registry.manifest("app", "v1")).isNull()
    }

    // ------------------------------------------------------------------------------------------------------- export

    private fun export(references: List<String>, options: ExportOptions): ByteArray =
        ByteArrayOutputStream().also { images.export(references.map { registry.reference(it) }, it, options) }.toByteArray()

    private fun names(archive: ByteArray): List<String> {
        val result = ArrayList<String>()
        TarArchiveInputStream(Compression.sniff(archive).decompress(ByteArrayInputStream(archive), Compression.DEFAULT_MAX_ZSTD_WINDOW)).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                assertThat(entry.modTime.time).isZero()
                assertThat(entry.longUserId).isZero()
                result += entry.name
            }
        }
        return result
    }

    private fun options(format: ArchiveFormat, compression: Compression = Compression.NONE, platforms: PlatformFilter = PlatformFilter.single(amd64)) =
        ExportOptions.builder().format(format).compression(compression).platforms(platforms).build()

    @Test
    fun `Docker 25 export has the layout docker save writes`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app", Compression.ZSTD)))
        registry.put("app", image, "v1")
        val (listener, events) = events()

        val bytes = ByteArrayOutputStream().also { images.export(registry.reference("app:v1"), it, ExportOptions.builder().platforms(PlatformFilter.single(amd64)).progress(listener).build()) }.toByteArray()

        val manifest = ImageManifest.parse(image.manifestBytes())
        val blobs = listOf(image.digest, manifest.config.digest) + manifest.layers.map { it.digest }
        assertThat(names(bytes)).containsExactlyElementsOf(listOf("oci-layout", "index.json", "manifest.json", "repositories", "blobs/", "blobs/sha256/") + blobs.map { ArchiveBuilder.blob(it) })
        val entries = untar(bytes)
        val entry = ImageIndex.parse(entries.getValue("index.json")).manifests.single()
        assertThat(entry.digest).isEqualTo(image.digest)
        assertThat(entry.annotations).containsEntry(Annotations.CONTAINERD_IMAGE_NAME, registry.reference("app:v1").toString()).containsEntry(Annotations.REF_NAME, "v1")
        val manifestJson = ArchiveJson.manifest(entries.getValue("manifest.json"), "test").single()
        assertThat(manifestJson.config).isEqualTo(ArchiveBuilder.blob(manifest.config.digest))
        assertThat(manifestJson.repoTags).containsExactly("${registry.registry.value}/app:v1")
        assertThat(manifestJson.layers).containsExactlyElementsOf(manifest.layers.map { ArchiveBuilder.blob(it.digest) })
        assertThat(manifestJson.layerSources!!.keys).containsExactlyElementsOf(configOf(image).rootfs.diffIds)
        assertThat(ArchiveJson.repositories(entries.getValue("repositories"), "test")).containsEntry("${registry.registry.value}/app", mapOf("v1" to manifest.layers.last().digest.hex))
        blobs.forEach { assertThat(entries.getValue(ArchiveBuilder.blob(it))).isEqualTo(image.manifests[it]?.second ?: image.blobs.getValue(it)) }
        assertThat(events.filter { it.kind == ProgressEvent.Kind.COMPLETED }.map { it.descriptor.digest }).containsExactlyInAnyOrderElementsOf(blobs.drop(1))
    }

    @Test
    fun `OCI and legacy export layouts`() {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = true)
        registry.put("app", image, "v1")
        val manifest = ImageManifest.parse(image.manifestBytes())

        val oci = export(listOf("app:v1"), options(ArchiveFormat.OCI))
        assertThat(names(oci)).containsExactlyElementsOf(listOf("oci-layout", "index.json", "blobs/", "blobs/sha256/") + (listOf(image.digest, manifest.config.digest) + manifest.layers.map { it.digest }).map { ArchiveBuilder.blob(it) })

        val legacy = export(listOf("app:v1"), options(ArchiveFormat.LEGACY))
        val layerFiles = manifest.layers.flatMap { listOf("${it.digest.hex}/", "${it.digest.hex}/layer.tar") }
        assertThat(names(legacy)).containsExactlyElementsOf(listOf("manifest.json", "repositories", "${manifest.config.digest.hex}.json") + layerFiles)
        val entry = ArchiveJson.manifest(untar(legacy).getValue("manifest.json"), "test").single()
        assertThat(entry.config).isEqualTo("${manifest.config.digest.hex}.json")
        assertThat(entry.layers).containsExactlyElementsOf(manifest.layers.map { "${it.digest.hex}/layer.tar" })
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ArchiveFormat::class)
    fun `export is deterministic in every compression and imports back to the same digest`(format: ArchiveFormat, @TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("zstd", Compression.ZSTD)), docker = format == ArchiveFormat.LEGACY)
        registry.put("app", image, "v1")
        for (compression in Compression.entries) {
            val bytes = export(listOf("app:v1"), options(format, compression))
            assertThat(export(listOf("app:v1"), options(format, compression))).isEqualTo(bytes)
            assertThat(Compression.sniff(bytes)).isEqualTo(compression)

            val path = Files.write(dir.resolve("app-$format-$compression.tar"), bytes)
            ImageArchive.open(path).use { archive ->
                assertThat(archive.format).isEqualTo(format)
                assertThat(archive.repoTags()).containsExactly("${registry.registry.value}/app:v1")
                archive.verify()
                val pushed = images.push(registry.reference("copy-${compression.name.lowercase()}:v1"), archive.source())
                if (format == ArchiveFormat.LEGACY) {
                    // no manifest in a legacy archive: the generated one has the same layers and config
                    val original = ImageManifest.parse(image.manifestBytes())
                    val generated = ImageManifest.parse(registry.manifest("copy-${compression.name.lowercase()}", "v1")!!.second)
                    assertThat(generated.layers.map { it.digest }).isEqualTo(original.layers.map { it.digest })
                    assertThat(generated.config.digest).isEqualTo(original.config.digest)
                } else {
                    assertThat(pushed.digest).isEqualTo(image.digest)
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
        assertThat(names).doesNotHaveDuplicates()
        assertThat(names).contains(ArchiveBuilder.blob(Digest.of(base.bytes)))
        ImageArchive.open(Files.write(dir.resolve("two.tar"), bytes)).use { archive ->
            assertThat(archive.images()).hasSize(2)
            assertThat(archive.image("${registry.registry.value}/two:v1").metadata().manifest.digest).isEqualTo(two.digest)
        }

        val multi = ImageBuilder.multiPlatform()
        val all = export(listOf("multi:v1"), options(ArchiveFormat.DOCKER_25, platforms = PlatformFilter.all()))
        ImageArchive.open(Files.write(dir.resolve("multi.tar"), all)).use { archive ->
            assertThat(archive.image().root.digest).isEqualTo(multi.digest)
            assertThat(archive.metadata(arm64).platform).isEqualTo(arm64)
            archive.verify()
        }
        val manifestJson = ArchiveJson.manifest(untar(all).getValue("manifest.json"), "test")
        assertThat(manifestJson).hasSize(3)
        assertThat(manifestJson.count { it.repoTags != null }).isEqualTo(1)
        val legacy = export(listOf("multi:v1"), options(ArchiveFormat.LEGACY, platforms = PlatformFilter.all()))
        ImageArchive.open(Files.write(dir.resolve("legacy.tar"), legacy)).use { archive ->
            assertThat(archive.images().map { it.metadata().platform }).containsExactly(amd64, arm64, Platform("linux", "arm", "v7"))
        }
    }

    @Test
    fun `a corrupt blob fails the export, a path export leaves no file`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single().digest
        registry.blobs("app")[layer] = registry.blob("app", layer)!!.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        val target = dir.resolve("app.tar")
        assertThatThrownBy { images.export(registry.reference("app:v1"), target) }.isInstanceOf(DigestMismatchException::class.java)
        assertThat(Files.list(dir).use { it.toList() }).isEmpty()

        registry.put("ok", ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("ok"))), "v1")
        images.export(registry.reference("ok:v1"), target, options(ArchiveFormat.OCI, Compression.GZIP))
        ImageArchive.open(target).use { assertThat(it.compression).isEqualTo(Compression.GZIP) }
    }

    @Test
    fun `interrupting an export stops it, a path export leaves no file`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer(mapOf("big.txt" to "y".repeat(200_000)))))
        registry.put("app", image, "v1")
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val release = java.util.concurrent.CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layer.digest) {
                // half of the layer, then nothing until the test ends
                exchange.sendResponseHeaders(200, layer.size)
                exchange.responseBody.write(registry.blob("app", digest)!!, 0, (layer.size / 2).toInt())
                exchange.responseBody.flush()
                release.await(20, java.util.concurrent.TimeUnit.SECONDS)
                exchange.close()
            }
            digest == layer.digest
        }
        val target = Files.createDirectories(dir.resolve("out")).resolve("app.tar")
        try {
            for (toPath in listOf(true, false)) {
                val started = java.util.concurrent.CountDownLatch(1)
                val options = ExportOptions.builder().progress { if (it.kind == ProgressEvent.Kind.STARTED && it.descriptor.digest == layer.digest) started.countDown() }.build()
                val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
                val caller = Thread.ofVirtual().start {
                    try {
                        if (toPath) images.export("${registry.registry.value}/app:v1", target, options) else images.export("${registry.registry.value}/app:v1", ByteArrayOutputStream(), options)
                    } catch (e: Throwable) {
                        failure.set(e)
                    }
                }
                assertThat(started.await(10, java.util.concurrent.TimeUnit.SECONDS)).describedAs("the layer download started").isTrue()
                caller.interrupt()
                assertThat(caller.join(java.time.Duration.ofSeconds(10))).describedAs("the export stopped").isTrue()
                assertThat(failure.get()).describedAs("to a path: $toPath").isInstanceOf(InterruptedException::class.java)
            }
            assertThat(Files.list(target.parent).use { it.toList() }).describedAs("no partial file").isEmpty()
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a reference by digest is exported without tags`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val byDigest = "${registry.registry.value}/app@${image.digest}"
        for (format in ArchiveFormat.entries) {
            val bytes = ByteArrayOutputStream().also { images.export(byDigest, it, options(format)) }.toByteArray()
            val entries = untar(bytes)
            if (format != ArchiveFormat.OCI) {
                assertThat(ArchiveJson.manifest(entries.getValue("manifest.json"), "test").single().repoTags).isNull()
                assertThat(ArchiveJson.repositories(entries.getValue("repositories"), "test")).isEmpty()
            }
            if (format != ArchiveFormat.LEGACY) {
                val entry = ImageIndex.parse(entries.getValue("index.json")).manifests.single()
                assertThat(entry.annotations).containsEntry(Annotations.CONTAINERD_IMAGE_NAME, byDigest).doesNotContainKey(Annotations.REF_NAME)
            }
            ImageArchive.open(Files.write(dir.resolve("$format.tar"), bytes)).use { archive ->
                assertThat(archive.repoTags()).isEmpty()
                val pushed = images.push(registry.reference("copy-${format.name.lowercase()}:v1"), archive.source())
                if (format != ArchiveFormat.LEGACY) assertThat(pushed.digest).isEqualTo(image.digest)
            }
        }
    }

    @Test
    fun `long paths - sha512 blobs - are written as PAX headers and read back`(@TempDir dir: Path) {
        val tar = ImageBuilder.layer("sha512", Compression.NONE).bytes
        val gz = ArchiveBuilder.compress(tar, Compression.GZIP)
        val layerDigest = Digest.compute(ByteArrayInputStream(gz), Digest.Algorithm.SHA512)
        val config = ImageConfig(architecture = "amd64", os = "linux", rootfs = de.cmdjulian.kirc.model.RootFs(diffIds = listOf(Digest.of(tar)))).encode()
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            de.cmdjulian.kirc.model.Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
            listOf(de.cmdjulian.kirc.model.Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, layerDigest, gz.size.toLong())),
        ).encode()
        registry.blobs("long")[Digest.of(config)] = config
        registry.blobs("long")[layerDigest] = gz
        registry.manifests("long")["v1"] = MediaTypes.OCI_MANIFEST to manifest
        registry.manifests("long")[Digest.of(manifest).toString()] = MediaTypes.OCI_MANIFEST to manifest

        for (format in ArchiveFormat.entries) {
            val bytes = ByteArrayOutputStream().also { images.export("${registry.registry.value}/long:v1", it, options(format)) }.toByteArray()
            val longName = if (format == ArchiveFormat.LEGACY) "${layerDigest.hex}/layer.tar" else "blobs/sha512/${layerDigest.hex}"
            assertThat(longName.length).isGreaterThan(100)
            assertThat(names(bytes)).contains(longName)
            for (compression in listOf(Compression.NONE, Compression.GZIP)) {
                ImageArchive.open(Files.write(dir.resolve("$format-$compression.tar"), ArchiveBuilder.compress(bytes, compression))).use { archive ->
                    archive.verify()
                    assertThat(archive.metadata().imageManifest.layers.single().digest).isEqualTo(layerDigest)
                    images.push(registry.reference("long-copy:${format.name.lowercase()}"), archive.source())
                }
            }
            assertThat(registry.blob("long-copy", layerDigest)).isEqualTo(gz)
        }
    }

    // -------------------------------------------------------------------------------------------------------- helpers

    private fun untar(archive: ByteArray): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        TarArchiveInputStream(Compression.sniff(archive).decompress(ByteArrayInputStream(archive), Compression.DEFAULT_MAX_ZSTD_WINDOW)).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                if (entry.isFile) result[entry.name] = tar.readAllBytes()
            }
        }
        return result
    }

    private fun events(): Pair<ProgressListener, MutableList<ProgressEvent>> {
        val events = CopyOnWriteArrayList<ProgressEvent>()
        return ProgressListener { events += it } to events
    }
}
