package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.TestImage
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** Reading archives: formats, compressions, entry order, platforms, names, verification and malformed input. */
class ImageArchiveTest {
    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val armV7 = Platform("linux", "arm", "v7")

    private fun archive(dir: Path, entries: Map<String, ByteArray>, compression: Compression = Compression.NONE, shuffle: Random? = null, options: ArchiveOptions = ArchiveOptions.DEFAULT): ImageArchive =
        ImageArchive.open(ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(entries, compression, shuffle)), options)

    private fun configOf(image: TestImage): ImageConfig = ImageConfig.parse(image.blobs.getValue(ImageManifest.parse(image.manifestBytes()).config.digest))

    enum class Format { OCI, DOCKER_25, LEGACY }

    private fun entries(format: Format, vararg images: Saved): Map<String, ByteArray> = when (format) {
        Format.OCI -> ArchiveBuilder.oci(*images)
        Format.DOCKER_25 -> ArchiveBuilder.docker25(*images)
        Format.LEGACY -> ArchiveBuilder.legacy(*images)
    }

    // ------------------------------------------------------------------------------------------------------ formats

    @ParameterizedTest(name = "{0}")
    @EnumSource(Format::class)
    fun `every format in every compression and entry order gives the same image`(format: Format, @TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = format == Format.LEGACY)
        val entries = entries(format, Saved(image, "app:v1"))
        for (compression in Compression.entries) {
            for (shuffle in listOf(null, Random(1), Random(2))) {
                archive(Files.createTempDirectory(dir, "a"), entries, compression, shuffle).use { archive ->
                    assertThat(archive.format.name).isEqualTo(format.name)
                    assertThat(archive.compression).isEqualTo(compression)
                    assertThat(archive.repoTags()).containsExactly("app:v1")
                    val image0 = archive.image()
                    assertThat(image0.reference.toString()).isEqualTo("docker.io/library/app:v1")
                    val metadata = archive.metadata()
                    assertThat(metadata.config.bytes()).isEqualTo(image.blobs.getValue(metadata.configDigest))
                    assertThat(metadata.platform).isEqualTo(amd64)
                    assertThat(metadata.repoTags).containsExactly("app:v1")
                    assertThat(metadata.index).isNull()
                    if (format == Format.LEGACY) {
                        // no manifest in the archive: a Docker schema 2 one with the uncompressed layer.tar files
                        assertThat(metadata.manifest.mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST)
                        assertThat(metadata.imageManifest.layers.map { it.digest }).isEqualTo(configOf(image).rootfs.diffIds)
                        assertThat(metadata.imageManifest.layers.map { it.mediaType }).containsOnly(MediaTypes.DOCKER_LAYER_TAR)
                    } else {
                        assertThat(metadata.manifest.digest).isEqualTo(image.digest)
                        assertThat(metadata.manifest.bytes()).isEqualTo(image.manifestBytes())
                    }
                    archive.verify()
                }
            }
        }
    }

    @Test
    fun `docker save of Docker 25 with the graphdriver - uncompressed layers in an OCI layout`(@TempDir dir: Path) {
        val layers = listOf(ImageBuilder.layer("base", Compression.NONE), ImageBuilder.layer("app", Compression.NONE))
        val image = ImageBuilder.image(amd64, layers = layers)
        archive(dir, ArchiveBuilder.docker25(Saved(image, "busybox:1.37.0"))).use { archive ->
            assertThat(archive.format).isEqualTo(ArchiveFormat.DOCKER_25)
            assertThat(archive.metadata().manifest.digest).isEqualTo(image.digest)
            assertThat(archive.metadata().imageManifest.layers.map { it.mediaType }).containsOnly(MediaTypes.OCI_LAYER_TAR)
            archive.verify()
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `layers compressed with gzip, zstd or not at all`(layerCompression: Compression, @TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("one", layerCompression), ImageBuilder.layer("two", layerCompression)))
        archive(dir, ArchiveBuilder.oci(Saved(image, "app:v1")), Compression.ZSTD).use { archive ->
            assertThat(archive.metadata().manifest.digest).isEqualTo(image.digest)
            archive.verify()
            for (layer in archive.metadata().imageManifest.layers) {
                val bytes = archive.blob(layer.digest, BlobReader { it.readAllBytes() })
                assertThat(bytes).isEqualTo(image.blobs.getValue(layer.digest))
                assertThat(Compression.sniff(bytes)).isEqualTo(layerCompression)
            }
        }
    }

    @Test
    fun `legacy archives with compressed layer files and LayerSources`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("gzip", Compression.GZIP), ImageBuilder.layer("zstd", Compression.ZSTD)))
        for (sources in listOf(true, false)) {
            archive(Files.createTempDirectory(dir, "a"), ArchiveBuilder.legacy(Saved(image, "app:v1"), compressedLayers = true, layerSources = sources)).use { archive ->
                val manifest = archive.metadata().imageManifest
                // zstd has no Docker media type: the generated manifest is an OCI one
                assertThat(archive.metadata().manifest.mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
                assertThat(manifest.layers.map { it.mediaType }).containsExactly(MediaTypes.OCI_LAYER_TAR_GZIP, MediaTypes.OCI_LAYER_TAR_ZSTD)
                assertThat(manifest.layers.map { it.digest }).isEqualTo(ImageManifest.parse(image.manifestBytes()).layers.map { it.digest })
                archive.verify()
            }
        }
    }

    @Test
    fun `symbolic links to layer files, as older docker save writes for shared layers`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base")))
        val entries = ArchiveBuilder.legacy(Saved(image, "app:v1"))
        val layerFile = entries.keys.first { it.endsWith("/layer.tar") }
        val layer = entries.remove(layerFile)!!
        entries["shared/layer.tar"] = layer
        val tar = ArchiveBuilder.tar(entries, links = mapOf(layerFile to "../shared/layer.tar"))
        ImageArchive.open(ArchiveBuilder.write(dir, "linked.tar", tar)).use { archive ->
            archive.verify()
            assertThat(archive.metadata().imageManifest.layers.single().digest).isEqualTo(configOf(image).rootfs.diffIds.single())
        }
    }

    // ---------------------------------------------------------------------------------------------------- platforms

    @Test
    fun `nested indexes and attestations are resolved like a pull`(@TempDir dir: Path) {
        val images = listOf(amd64, arm64, armV7).map { ImageBuilder.image(it, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer(it.format()))) }
        val inner = ImageBuilder.index(images.drop(1) + images.drop(1).map { ImageBuilder.attestation(it) })
        val outer = ImageBuilder.index(listOf(images[0], ImageBuilder.attestation(images[0]), inner))
        for (format in listOf(Format.OCI, Format.DOCKER_25)) {
            archive(Files.createTempDirectory(dir, "a"), entries(format, Saved(outer, "multi:v1")), Compression.GZIP, Random(3)).use { archive ->
                val arm = archive.metadata(arm64)
                assertThat(arm.index!!.digest).isEqualTo(outer.digest)
                assertThat(arm.manifest.digest).isEqualTo(images[1].digest)
                assertThat(arm.platform).isEqualTo(arm64)
                assertThat(archive.metadata(PlatformMatcher.only(armV7)).config.parsed.variant).isEqualTo("v7")
                assertThat(archive.image().metadata(amd64).manifest.digest).isEqualTo(images[0].digest)
                assertThatThrownBy { archive.metadata(Platform("linux", "s390x")) }.isInstanceOf(PlatformNotFoundException::class.java)
                archive.verify()
            }
        }
    }

    @Test
    fun `docker save of the containerd image store - an index whose other platforms are not in the archive`(@TempDir dir: Path) {
        val images = listOf(amd64, arm64, armV7).map { ImageBuilder.image(it, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer(it.format()))) }
        val attestations = images.map { ImageBuilder.attestation(it) }
        val index = ImageBuilder.index(images + attestations)
        for (compression in listOf(Compression.NONE, Compression.GZIP)) {
            // pulled for amd64 only: the image is that platform's manifest, as docker push pushes it
            val one = ArchiveBuilder.partial(ArchiveBuilder.docker25(Saved(index, "busybox:1.37.0")), images.drop(1) + attestations, images.take(1))
            archive(Files.createTempDirectory(dir, "a"), one, compression, Random(4)).use { archive ->
                assertThat(archive.repoTags()).containsExactly("busybox:1.37.0")
                val image = archive.image()
                assertThat(image.root.digest).isEqualTo(images[0].digest)
                assertThat(image.root.platform).isEqualTo(amd64)
                assertThat(archive.metadata().manifest.digest).isEqualTo(images[0].digest)
                assertThat(archive.metadata(amd64).index).isNull()
                assertThatThrownBy { archive.metadata(arm64) }.isInstanceOf(PlatformNotFoundException::class.java)
                archive.verify()
            }

            // two platforms and the attestation of one: a new index of what is there
            val two = ArchiveBuilder.partial(
                ArchiveBuilder.docker25(Saved(index, "busybox:1.37.0")),
                listOf(images[2], attestations[1], attestations[2]),
                listOf(images[0], images[1], attestations[0]),
            )
            archive(Files.createTempDirectory(dir, "a"), two, compression).use { archive ->
                val root = archive.image().root
                assertThat(root.digest).isNotEqualTo(index.digest)
                val reduced = de.cmdjulian.kirc.model.ImageIndex.parse(archive.blob(root.digest, BlobReader { it.readAllBytes() }))
                assertThat(reduced.manifests.map { it.digest }).containsExactly(images[0].digest, images[1].digest, attestations[0].digest)
                assertThat(archive.metadata(arm64).manifest.digest).isEqualTo(images[1].digest)
                assertThat(archive.metadata(arm64).index!!.digest).isEqualTo(root.digest)
                assertThatThrownBy { archive.metadata(armV7) }.isInstanceOf(PlatformNotFoundException::class.java)
                archive.verify()
            }
        }

        // no platform at all is corrupt
        val none = ArchiveBuilder.partial(ArchiveBuilder.oci(Saved(index, "busybox:1.37.0")), images + attestations, emptyList())
        assertThatThrownBy { archive(Files.createTempDirectory(dir, "a"), none) }.isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("no platform image")
    }

    @Test
    fun `a single image manifest of another platform is taken unless a platform is asked for`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "riscv64"))
        archive(dir, ArchiveBuilder.oci(Saved(image, "app:v1"))).use { archive ->
            assertThat(archive.metadata().platform).isEqualTo(Platform("linux", "riscv64"))
            assertThatThrownBy { archive.metadata(amd64) }.isInstanceOf(PlatformNotFoundException::class.java)
        }
    }

    // ------------------------------------------------------------------------------------------------------- images

    @ParameterizedTest(name = "{0}")
    @EnumSource(Format::class)
    fun `several images are chosen by repository tag`(format: Format, @TempDir dir: Path) {
        val one = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("one")))
        val two = ImageBuilder.image(arm64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("two")))
        archive(dir, entries(format, Saved(one, "one:v1"), Saved(two, "ghcr.io/acme/two:v2")), Compression.ZSTD, Random(4)).use { archive ->
            assertThat(archive.images()).hasSize(2)
            assertThat(archive.repoTags()).containsExactly("one:v1", "ghcr.io/acme/two:v2")
            assertThatThrownBy { archive.image() }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("one:v1")
            assertThat(archive.image("one:v1").metadata().platform).isEqualTo(amd64)
            assertThat(archive.image("docker.io/library/one:v1").metadata().platform).isEqualTo(amd64)
            assertThat(archive.image("ghcr.io/acme/two:v2").metadata().platform).isEqualTo(arm64)
            assertThat(archive.images()[1].reference.toString()).isEqualTo("ghcr.io/acme/two:v2")
            assertThatThrownBy { archive.image("three:v3") }.isInstanceOf(IllegalArgumentException::class.java)
            archive.verify()
        }
    }

    @Test
    fun `untagged images and OCI ref names`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        archive(dir, ArchiveBuilder.oci(Saved(image, null))).use { archive ->
            assertThat(archive.image().repoTags).isEmpty()
            assertThat(archive.image().reference).isNull()
            assertThat(archive.image().refName).isNull()
        }
        archive(Files.createTempDirectory(dir, "a"), ArchiveBuilder.oci(Saved(image, "app:latest"))).use { archive ->
            assertThat(archive.image().refName).isEqualTo("latest")
            assertThat(archive.image("latest").root.digest).isEqualTo(image.digest)
        }
    }

    // ------------------------------------------------------------------------------------------------- input stream

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `an input stream is spooled to one temporary file, deleted on close`(compression: Compression) {
        val image = ImageBuilder.image(amd64)
        val bytes = ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1")), compression)
        val before = kircTempFiles()
        val archive = ImageArchive.open(ByteArrayInputStream(bytes))
        assertThat(kircTempFiles() - before).hasSize(1)
        archive.use {
            assertThat(it.compression).isEqualTo(Compression.NONE)
            assertThat(it.metadata().manifest.digest).isEqualTo(image.digest)
            it.verify()
        }
        assertThat(kircTempFiles()).isEqualTo(before)

        assertThatThrownBy { ImageArchive.open(ByteArrayInputStream(bytes.copyOf(bytes.size / 2))) }.isInstanceOf(CorruptArchiveException::class.java)
        assertThat(kircTempFiles()).describedAs("no spool left after a failure").isEqualTo(before)
    }

    private fun kircTempFiles(): Set<String> = File(System.getProperty("java.io.tmpdir")).list().orEmpty().filter { it.startsWith("kirc-archive-") }.toSet()

    // ------------------------------------------------------------------------------------------------- verification

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `a layer that does not match its diff id is found`(layerCompression: Compression, @TempDir dir: Path) {
        val good = ImageBuilder.layer("good", layerCompression)
        val other = ImageBuilder.layer("other", layerCompression)
        // the config claims the diff id of another layer
        val lying = de.cmdjulian.kirc.image.TestLayer(good.bytes, other.diffId, good.mediaType, good.tar)
        val image = ImageBuilder.image(amd64, layers = listOf(lying))
        archive(dir, ArchiveBuilder.oci(Saved(image, "app:v1"))).use { archive ->
            assertThatThrownBy { archive.verify() }.isInstanceOf(DigestMismatchException::class.java).hasMessageContaining("diff id")
        }
    }

    @Test
    fun `a blob that does not match its digest is found`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val entries = ArchiveBuilder.oci(Saved(image, "app:v1"))
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val bytes = entries.getValue(ArchiveBuilder.blob(layer.digest)).copyOf()
        bytes[bytes.size - 9] = (bytes[bytes.size - 9] + 1).toByte()
        entries[ArchiveBuilder.blob(layer.digest)] = bytes
        archive(dir, entries).use { archive ->
            assertThatThrownBy { archive.verify() }.isInstanceOf(DigestMismatchException::class.java)
            assertThatThrownBy { archive.blob(layer.digest, BlobReader { it.readAllBytes() }) }.isInstanceOf(DigestMismatchException::class.java)
        }
    }

    // ---------------------------------------------------------------------------------------------- malformed input

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `truncated archives are corrupt`(compression: Compression, @TempDir dir: Path) {
        val random = Random(7)
        val content = String(CharArray(200_000) { 'a' + random.nextInt(26) })
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer(mapOf("big.txt" to content))))
        val bytes = ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1")), compression)
        for (cut in listOf(bytes.size / 3, bytes.size / 2, bytes.size * 2 / 3)) {
            val file = ArchiveBuilder.write(dir, "cut-$cut.tar", bytes.copyOf(cut))
            assertThatThrownBy {
                ImageArchive.open(file).use { archive ->
                    archive.metadata()
                    archive.verify()
                }
            }.describedAs("cut at $cut of ${bytes.size}").isInstanceOf(CorruptArchiveException::class.java)
        }
    }

    @Test
    fun `malformed archives are corrupt with a clear message`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        fun open(name: String, entries: Map<String, ByteArray>, compression: Compression = Compression.NONE) =
            ImageArchive.open(ArchiveBuilder.write(dir, "$name.tar", ArchiveBuilder.tar(entries, compression))).use { it.metadata() }

        assertThatThrownBy { ImageArchive.open(ArchiveBuilder.write(dir, "random.tar", Random(5).nextBytes(10_000))) }
            .isInstanceOf(CorruptArchiveException::class.java)
        assertThatThrownBy { open("empty", mapOf("hello.txt" to "hi".encodeToByteArray())) }
            .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("neither manifest.json nor index.json")
        assertThatThrownBy { open("bad-json", mapOf("manifest.json" to "[{".encodeToByteArray())) }
            .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("manifest.json")
        assertThatThrownBy { open("bad-index", mapOf("oci-layout" to """{"imageLayoutVersion":"1.0.0"}""".encodeToByteArray(), "index.json" to "{}".encodeToByteArray())) }
            .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("index.json")
        assertThatThrownBy { open("bad-layout", ArchiveBuilder.oci(Saved(image, "app:v1")).apply { put("oci-layout", """{"imageLayoutVersion":"2.0.0"}""".encodeToByteArray()) }) }
            .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("2.0.0")

        val missingManifest = ArchiveBuilder.oci(Saved(image, "app:v1")).apply { remove(ArchiveBuilder.blob(image.digest)) }
        for (compression in Compression.entries) {
            assertThatThrownBy { open("missing-manifest-$compression", missingManifest, compression) }
                .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("blob ${image.digest} missing")
        }

        val legacy = ArchiveBuilder.legacy(Saved(image, "app:v1"))
        val missingLayer = LinkedHashMap(legacy).apply { remove(keys.first { it.endsWith("layer.tar") }) }
        assertThatThrownBy { open("missing-layer", missingLayer) }.isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("layer.tar")
        val missingConfig = LinkedHashMap(legacy).apply { remove(keys.first { it.endsWith(".json") && '/' !in it && it != "manifest.json" }) }
        assertThatThrownBy { open("missing-config", missingConfig) }.isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("config")
        val extraLayer = ArchiveJson.manifest(legacy.getValue("manifest.json"), "test").map { ManifestJsonEntry(it.config, it.repoTags, it.layers + it.layers) }
        assertThatThrownBy { open("layer-count", LinkedHashMap(legacy).apply { put("manifest.json", ArchiveJson.encodeManifest(extraLayer)) }) }
            .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("diff ids")
    }

    @Test
    fun `an archive with too many entries is refused`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val entries = ArchiveBuilder.docker25(Saved(image, "app:v1"))
        (1..50).forEach { entries["filler/$it"] = ByteArray(0) }
        val limited = ArchiveOptions.builder().maxEntries(40).build()
        for (compression in Compression.entries) {
            assertThatThrownBy { archive(Files.createTempDirectory(dir, "a"), entries, compression, options = limited) }
                .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("more than 40 entries")
            archive(Files.createTempDirectory(dir, "a"), entries, compression).use { assertThat(it.metadata().manifest.digest).isEqualTo(image.digest) }
        }
        assertThat(ArchiveOptions.DEFAULT.maxEntries).isEqualTo(100_000)
    }

    @Test
    fun `size caps on metadata`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val huge = ByteArray(5 * 1024 * 1024) { ' '.code.toByte() }.also { "[]".encodeToByteArray().copyInto(it) }
        for (compression in Compression.entries) {
            val entries = ArchiveBuilder.docker25(Saved(image, "app:v1")).apply { put("manifest.json", huge) }
            assertThatThrownBy { archive(Files.createTempDirectory(dir, "a"), entries, compression) }
                .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("manifest.json")
        }
        // a compressed archive keeps its JSON in memory, up to maxMetadata
        val small = ArchiveOptions.builder().maxMetadata(1024).build()
        assertThatThrownBy { archive(dir, ArchiveBuilder.docker25(Saved(image, "app:v1")), Compression.GZIP, options = small) }
            .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("metadata")
        archive(Files.createTempDirectory(dir, "a"), ArchiveBuilder.docker25(Saved(image, "app:v1")), Compression.NONE, options = small).use {
            assertThat(it.metadata().manifest.digest).isEqualTo(image.digest)
        }
    }

    // -------------------------------------------------------------------------------------------------------- zstd

    @Test
    fun `zstd windows above the limit are rejected before they are allocated`() {
        val content = "hello zstd".encodeToByteArray()
        val skippable = byteArrayOf(0x50, 0x2a, 0x4d, 0x18, 3, 0, 0, 0, 1, 2, 3)
        val ok = ArchiveBuilder.zstdFrame(content, 20) + skippable + ArchiveBuilder.zstdFrame(content, 22)
        assertThat(Compression.ZSTD.decompress(ByteArrayInputStream(ok), 4L shl 20).readAllBytes()).isEqualTo(content + content)

        val tooLarge = ArchiveBuilder.zstdFrame(content, 20) + ArchiveBuilder.zstdFrame(content, 31)
        assertThatThrownBy { Compression.ZSTD.decompress(ByteArrayInputStream(tooLarge), Compression.DEFAULT_MAX_ZSTD_WINDOW).readAllBytes() }
            .isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("window")
        // also when the header arrives one byte at a time
        val slow = object : java.io.FilterInputStream(ByteArrayInputStream(tooLarge)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1))
        }
        assertThatThrownBy { Compression.ZSTD.decompress(slow, 1L shl 20).readAllBytes() }.isInstanceOf(CorruptArchiveException::class.java)
    }

    @Test
    fun `zstd frame headers - single segments and dictionary ids`() {
        val small = "hello zstd".encodeToByteArray()
        val medium = Random(8).nextBytes(300)
        // a single segment's window is its content size, in a field of 1, 2 (plus 256), 4 or 8 bytes
        for ((content, sizeBytes) in listOf(small to 1, medium to 2, small to 4, small to 8)) {
            val frame = ArchiveBuilder.zstdFrame(content, null, sizeBytes)
            assertThat(Compression.ZSTD.decompress(ByteArrayInputStream(frame), 1L shl 20).readAllBytes()).describedAs("$sizeBytes bytes").isEqualTo(content)
        }
        for (sizeBytes in listOf(2, 4, 8)) {
            val huge = ArchiveBuilder.zstdFrame(small, null, sizeBytes, declaredSize = if (sizeBytes == 2) 65_000 else 1L shl 30)
            assertThatThrownBy { Compression.ZSTD.decompress(ByteArrayInputStream(huge), 16 * 1024).readAllBytes() }
                .describedAs("$sizeBytes bytes").isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("window")
        }
        // a window descriptor with a content size field: the window counts, not the content size
        val sized = ArchiveBuilder.zstdFrame(small, 20, sizeBytes = 8, declaredSize = small.size.toLong())
        assertThat(Compression.ZSTD.decompress(ByteArrayInputStream(sized), 1L shl 20).readAllBytes()).isEqualTo(small)

        // dictionary ids (which the decoder does not support) are stepped over: the guard checks the window after them
        for (dictionaryBytes in listOf(1, 2, 4)) {
            for (frame in listOf(ArchiveBuilder.zstdFrame(small, 20, dictionaryBytes = dictionaryBytes), ArchiveBuilder.zstdFrame(small, null, 4, dictionaryBytes))) {
                val guarded = ZstdWindowGuard(ByteArrayInputStream(frame + frame), 1L shl 20).readAllBytes()
                assertThat(guarded).describedAs("dictionary id of $dictionaryBytes bytes").isEqualTo(frame + frame)
            }
            val tooLarge = ArchiveBuilder.zstdFrame(small, 20) + ArchiveBuilder.zstdFrame(small, 25, dictionaryBytes = dictionaryBytes)
            assertThatThrownBy { ZstdWindowGuard(ByteArrayInputStream(tooLarge), 1L shl 20).readAllBytes() }.isInstanceOf(CorruptArchiveException::class.java)
        }
    }

    @Test
    fun `zstd archives and layers starting with a skippable frame, as pzstd writes them`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val bytes = ArchiveBuilder.pzstd(ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1"))))
        assertThat(Compression.sniff(bytes)).isEqualTo(Compression.ZSTD)
        ImageArchive.open(ArchiveBuilder.write(dir, "pzstd.tar.zst", bytes)).use { archive ->
            assertThat(archive.compression).isEqualTo(Compression.ZSTD)
            assertThat(archive.metadata().manifest.digest).isEqualTo(image.digest)
            archive.verify()
        }
        ImageArchive.open(ByteArrayInputStream(bytes)).use { assertThat(it.metadata().manifest.digest).isEqualTo(image.digest) }

        // a layer written that way is a zstd layer, not an uncompressed one
        val tar = ImageBuilder.layer("pzstd", Compression.NONE).bytes
        val layer = de.cmdjulian.kirc.image.TestLayer(ArchiveBuilder.pzstd(tar), de.cmdjulian.kirc.model.Digest.of(tar), MediaTypes.OCI_LAYER_TAR_ZSTD)
        val withLayer = ImageBuilder.image(amd64, layers = listOf(layer))
        archive(Files.createTempDirectory(dir, "a"), ArchiveBuilder.oci(Saved(withLayer, "app:v1"))).use { archive ->
            assertThat(archive.compressionOf(layer.descriptor.digest)).isEqualTo(Compression.ZSTD)
            archive.verify()
        }
    }

    @Test
    fun `a zstd archive with a large window is refused under a lower limit`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val tar = ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")))
        val file = ArchiveBuilder.write(dir, "window.tar.zst", ArchiveBuilder.zstdFrame(tar, 27))
        ImageArchive.open(file).use { assertThat(it.metadata().manifest.digest).isEqualTo(image.digest) }
        val limited = ArchiveOptions.builder().maxZstdWindow(64L shl 20).build()
        assertThatThrownBy { ImageArchive.open(file, limited) }.isInstanceOf(CorruptArchiveException::class.java).hasMessageContaining("window")
    }

    @Test
    fun `compression output is deterministic and sniffed by magic bytes`() {
        val data = Random(6).nextBytes(300_000) + ByteArray(300_000)
        for (compression in Compression.entries) {
            val one = compress(data, compression)
            assertThat(compress(data, compression)).isEqualTo(one)
            assertThat(Compression.sniff(one)).isEqualTo(compression)
            assertThat(compression.decompress(ByteArrayInputStream(one), Compression.DEFAULT_MAX_ZSTD_WINDOW).readAllBytes()).isEqualTo(data)
            val streamed = CompressingInputStream(ByteArrayInputStream(data), compression).readAllBytes()
            assertThat(streamed).isEqualTo(one)
        }
        // gzip without name and with modification time 0
        assertThat(compress(data, Compression.GZIP).copyOfRange(3, 8)).containsOnly(0)
    }

    private fun compress(data: ByteArray, compression: Compression): ByteArray =
        java.io.ByteArrayOutputStream().also { out -> compression.compress(out).use { it.write(data) } }.toByteArray()

    @Test
    fun `multi-member gzip archives are read to the end`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer(mapOf("a.txt" to "x".repeat(100_000)))))
        val tar = ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")))
        val half = tar.size / 2
        val members = ArchiveBuilder.compress(tar.copyOf(half), Compression.GZIP) + ArchiveBuilder.compress(tar.copyOfRange(half, tar.size), Compression.GZIP)
        ImageArchive.open(ArchiveBuilder.write(dir, "members.tar.gz", members)).use { archive ->
            archive.verify()
            assertThat(archive.metadata().manifest.digest).isEqualTo(image.digest)
        }
        ImageArchive.open(ByteArrayInputStream(members)).use { it.verify() }
    }
}
