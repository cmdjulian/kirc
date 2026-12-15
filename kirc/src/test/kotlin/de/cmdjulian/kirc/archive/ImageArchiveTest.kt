package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.ArchiveException
import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.TestImage
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

/** Reading archives: formats, compressions, entry order, platforms, names, verification and malformed input. */
class ImageArchiveTest {
    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val armV7 = Platform("linux", "arm", "v7")

    private fun archive(
        dir: Path,
        entries: Map<String, ByteArray>,
        compression: Compression = Compression.NONE,
        shuffle: Random? = null,
        vararg options: ArchiveOption,
    ): ImageArchive = ImageArchive.open(ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(entries, compression, shuffle)), *options)

    private fun configOf(image: TestImage): ImageConfig =
        ImageConfig.parse(image.blobs.getValue(ImageManifest.parse(image.manifestBytes()).config.digest))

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
        val image =
            ImageBuilder.image(
                amd64,
                layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")),
                docker = format == Format.LEGACY,
            )
        val entries = entries(format, Saved(image, "app:v1"))
        for (compression in Compression.entries) {
            for (shuffle in listOf(null, Random(1), Random(2))) {
                archive(Files.createTempDirectory(dir, "a"), entries, compression, shuffle).use { archive ->
                    archive.format.name shouldBe format.name
                    archive.compression shouldBe compression
                    archive.repoTags().shouldContainExactly("app:v1")
                    val image0 = archive.image()
                    image0.reference.toString() shouldBe "docker.io/library/app:v1"
                    val metadata = archive.metadata()
                    metadata.config.bytes() shouldBe image.blobs.getValue(metadata.configDigest)
                    metadata.platform shouldBe amd64
                    metadata.repoTags.shouldContainExactly("app:v1")
                    metadata.index.shouldBeNull()
                    if (format == Format.LEGACY) {
                        // no manifest in the archive: a Docker schema 2 one with the uncompressed layer.tar files
                        metadata.manifest.mediaType shouldBe MediaTypes.DOCKER_MANIFEST
                        metadata.imageManifest.layers.map { it.digest } shouldBe configOf(image).rootfs.diffIds
                        metadata.imageManifest.layers.map { it.mediaType }.shouldContainOnly(MediaTypes.DOCKER_LAYER_TAR)
                    } else {
                        metadata.manifest.digest shouldBe image.digest
                        metadata.manifest.bytes() shouldBe image.manifestBytes()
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
            archive.format shouldBe ArchiveFormat.DOCKER_25
            archive.metadata().manifest.digest shouldBe image.digest
            archive.metadata().imageManifest.layers.map { it.mediaType }.shouldContainOnly(MediaTypes.OCI_LAYER_TAR)
            archive.verify()
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `layers compressed with gzip, zstd or not at all`(layerCompression: Compression, @TempDir dir: Path) {
        val image =
            ImageBuilder.image(
                amd64,
                layers = listOf(ImageBuilder.layer("one", layerCompression), ImageBuilder.layer("two", layerCompression)),
            )
        archive(dir, ArchiveBuilder.oci(Saved(image, "app:v1")), Compression.ZSTD).use { archive ->
            archive.metadata().manifest.digest shouldBe image.digest
            archive.verify()
            for (layer in archive.metadata().imageManifest.layers) {
                val bytes = archive.blob(layer.digest) { it.readAllBytes() }
                bytes shouldBe image.blobs.getValue(layer.digest)
                Compression.sniff(bytes) shouldBe layerCompression
            }
        }
    }

    @Test
    fun `legacy archives with compressed layer files and LayerSources`(@TempDir dir: Path) {
        val image =
            ImageBuilder.image(
                amd64,
                layers = listOf(ImageBuilder.layer("gzip", Compression.GZIP), ImageBuilder.layer("zstd", Compression.ZSTD)),
            )
        for (sources in listOf(true, false)) {
            archive(
                Files.createTempDirectory(dir, "a"),
                ArchiveBuilder.legacy(Saved(image, "app:v1"), compressedLayers = true, layerSources = sources),
            ).use { archive ->
                val manifest = archive.metadata().imageManifest
                // zstd has no Docker media type: the generated manifest is an OCI one
                archive.metadata().manifest.mediaType shouldBe MediaTypes.OCI_MANIFEST
                manifest.layers.map { it.mediaType }.shouldContainExactly(MediaTypes.OCI_LAYER_TAR_GZIP, MediaTypes.OCI_LAYER_TAR_ZSTD)
                manifest.layers.map { it.digest } shouldBe ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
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
            archive.metadata().imageManifest.layers.single().digest shouldBe configOf(image).rootfs.diffIds.single()
        }
    }

    // ---------------------------------------------------------------------------------------------------- platforms

    @Test
    fun `nested indexes and attestations are resolved like a pull`(@TempDir dir: Path) {
        val images =
            listOf(amd64, arm64, armV7).map {
                ImageBuilder.image(it, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer(it.format())))
            }
        val inner = ImageBuilder.index(images.drop(1) + images.drop(1).map { ImageBuilder.attestation(it) })
        val outer = ImageBuilder.index(listOf(images[0], ImageBuilder.attestation(images[0]), inner))
        for (format in listOf(Format.OCI, Format.DOCKER_25)) {
            val saved = entries(format, Saved(outer, "multi:v1"))
            archive(Files.createTempDirectory(dir, "a"), saved, Compression.GZIP, Random(3)).use { archive ->
                val arm = archive.metadata(arm64)
                arm.index!!.digest shouldBe outer.digest
                arm.manifest.digest shouldBe images[1].digest
                arm.platform shouldBe arm64
                archive.metadata(PlatformMatcher.only(armV7)).config.parsed.variant shouldBe "v7"
                archive.image().metadata(amd64).manifest.digest shouldBe images[0].digest
                shouldThrow<PlatformNotFoundException> { archive.metadata(Platform("linux", "s390x")) }
                archive.verify()
            }
        }
    }

    @Test
    fun `docker save of the containerd image store - an index whose other platforms are not in the archive`(@TempDir dir: Path) {
        val images =
            listOf(amd64, arm64, armV7).map {
                ImageBuilder.image(it, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer(it.format())))
            }
        val attestations = images.map { ImageBuilder.attestation(it) }
        val index = ImageBuilder.index(images + attestations)
        for (compression in listOf(Compression.NONE, Compression.GZIP)) {
            // pulled for amd64 only: the image is that platform's manifest, as docker push pushes it
            val one =
                ArchiveBuilder.partial(
                    ArchiveBuilder.docker25(Saved(index, "busybox:1.37.0")),
                    images.drop(1) + attestations,
                    images.take(1),
                )
            archive(Files.createTempDirectory(dir, "a"), one, compression, Random(4)).use { archive ->
                archive.repoTags().shouldContainExactly("busybox:1.37.0")
                val image = archive.image()
                image.root.digest shouldBe images[0].digest
                image.root.platform shouldBe amd64
                archive.metadata().manifest.digest shouldBe images[0].digest
                archive.metadata(amd64).index.shouldBeNull()
                shouldThrow<PlatformNotFoundException> { archive.metadata(arm64) }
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
                root.digest shouldNotBe index.digest
                val reduced = ImageIndex.parse(archive.blob(root.digest) { it.readAllBytes() })
                reduced.manifests.map { it.digest }.shouldContainExactly(images[0].digest, images[1].digest, attestations[0].digest)
                archive.metadata(arm64).manifest.digest shouldBe images[1].digest
                archive.metadata(arm64).index!!.digest shouldBe root.digest
                shouldThrow<PlatformNotFoundException> { archive.metadata(armV7) }
                archive.verify()
            }
        }

        // no platform at all is corrupt
        val none = ArchiveBuilder.partial(ArchiveBuilder.oci(Saved(index, "busybox:1.37.0")), images + attestations, emptyList())
        shouldThrow<CorruptArchiveException> { archive(Files.createTempDirectory(dir, "a"), none) }.message shouldContain
            "no platform image"
    }

    @Test
    fun `a single image manifest of another platform is taken unless a platform is asked for`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "riscv64"))
        archive(dir, ArchiveBuilder.oci(Saved(image, "app:v1"))).use { archive ->
            archive.metadata().platform shouldBe Platform("linux", "riscv64")
            shouldThrow<PlatformNotFoundException> { archive.metadata(amd64) }
        }
    }

    // ------------------------------------------------------------------------------------------------------- images

    @ParameterizedTest(name = "{0}")
    @EnumSource(Format::class)
    fun `several images are chosen by repository tag`(format: Format, @TempDir dir: Path) {
        val one = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("one")))
        val two = ImageBuilder.image(arm64, layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("two")))
        archive(dir, entries(format, Saved(one, "one:v1"), Saved(two, "ghcr.io/acme/two:v2")), Compression.ZSTD, Random(4)).use { archive ->
            archive.images() shouldHaveSize 2
            archive.repoTags().shouldContainExactly("one:v1", "ghcr.io/acme/two:v2")
            shouldThrow<ArchiveException> { archive.image() }.message shouldContain "one:v1"
            archive.image("one:v1").metadata().platform shouldBe amd64
            archive.image("docker.io/library/one:v1").metadata().platform shouldBe amd64
            archive.image("ghcr.io/acme/two:v2").metadata().platform shouldBe arm64
            archive.images()[1].reference.toString() shouldBe "ghcr.io/acme/two:v2"
            shouldThrow<ArchiveException> { archive.image("three:v3") }
            archive.verify()
        }
    }

    @Test
    fun `untagged images and OCI ref names`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        archive(dir, ArchiveBuilder.oci(Saved(image, null))).use { archive ->
            archive.image().repoTags.shouldBeEmpty()
            archive.image().reference.shouldBeNull()
            archive.image().refName.shouldBeNull()
        }
        archive(Files.createTempDirectory(dir, "a"), ArchiveBuilder.oci(Saved(image, "app:latest"))).use { archive ->
            archive.image().refName shouldBe "latest"
            archive.image("latest").root.digest shouldBe image.digest
        }
    }

    @Test
    fun `an OCI ref name shared by several images is ambiguous`(@TempDir dir: Path) {
        // W04: the first image named latest was taken silently, while an OCI layout directory refuses the name
        val one = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("one")))
        val two = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("two")))
        archive(dir, ArchiveBuilder.oci(Saved(one, "one:latest"), Saved(two, "two:latest"))).use { archive ->
            val error = shouldThrow<ArchiveException> { archive.image("latest") }
            error.message shouldContain "latest names 2 images"
            error.message shouldContain "one:latest"
            error.message shouldContain "two:latest"
            archive.image("one:latest").root.digest shouldBe one.digest
            archive.image("docker.io/library/two:latest").root.digest shouldBe two.digest
        }
    }

    @Test
    fun `an image tagged twice is found by each of its OCI ref names`(@TempDir dir: Path) {
        // W63: docker save writes one index entry per tag; only the first entry's ref name was matched
        val image = ImageBuilder.image(amd64)
        archive(dir, ArchiveBuilder.docker25(Saved(image, "app:latest"), Saved(image, "app:t2"))).use { archive ->
            archive.images() shouldHaveSize 1
            archive.image("latest").root.digest shouldBe image.digest
            archive.image("t2").root.digest shouldBe image.digest
            archive.image("app:t2").root.digest shouldBe image.digest
            shouldThrow<ArchiveException> { archive.image("t3") }.message shouldContain "app:latest, app:t2"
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
        kircTempFiles() - before shouldHaveSize 1
        archive.use {
            it.compression shouldBe compression
            it.metadata().manifest.digest shouldBe image.digest
            it.verify()
        }
        kircTempFiles() shouldBe before

        shouldThrow<CorruptArchiveException> { ImageArchive.open(ByteArrayInputStream(bytes.copyOf(bytes.size / 2))) }
        withClue("no spool left after a failure") { kircTempFiles() shouldBe before }
    }

    @Test
    fun `errors of an input stream name the stream, not its deleted spool file`() {
        // W28: the messages named the temporary spool file, which is deleted when opening fails
        val notAnArchive = ArchiveBuilder.tar(mapOf("hello.txt" to "hi".encodeToByteArray()))
        shouldThrow<CorruptArchiveException> { ImageArchive.open(ByteArrayInputStream(notAnArchive)) }.message.let {
            it shouldContain "<stream> is no image archive"
            it shouldNotContain "kirc-archive-"
        }
        shouldThrow<CorruptArchiveException> { ImageArchive.open(ByteArrayInputStream(Random(5).nextBytes(10_000))) }.message.let {
            it shouldContain "<stream>"
            it shouldNotContain "kirc-archive-"
        }
    }

    private fun kircTempFiles(): Set<String> =
        File(System.getProperty("java.io.tmpdir")).list().orEmpty().filter { it.startsWith("kirc-archive-") }.toSet()

    // ------------------------------------------------------------------------------------------------- verification

    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `a layer that does not match its diff id is found`(layerCompression: Compression, @TempDir dir: Path) {
        val good = ImageBuilder.layer("good", layerCompression)
        val other = ImageBuilder.layer("other", layerCompression)
        // the config claims the diff id of another layer
        val lying = TestLayer(good.bytes, other.diffId, good.mediaType, good.tar)
        val image = ImageBuilder.image(amd64, layers = listOf(lying))
        archive(dir, ArchiveBuilder.oci(Saved(image, "app:v1"))).use { archive ->
            shouldThrow<DigestMismatchException> { archive.verify() }.message shouldContain "diff id"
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
            shouldThrow<DigestMismatchException> { archive.verify() }
            shouldThrow<DigestMismatchException> { archive.blob(layer.digest) { it.readAllBytes() } }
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
            withClue("cut at $cut of ${bytes.size}") {
                shouldThrow<CorruptArchiveException> {
                    ImageArchive.open(file).use { archive ->
                        archive.metadata()
                        archive.verify()
                    }
                }
            }
        }
    }

    @Test
    fun `malformed archives are corrupt with a clear message`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        fun open(name: String, entries: Map<String, ByteArray>, compression: Compression = Compression.NONE) =
            ImageArchive.open(ArchiveBuilder.write(dir, "$name.tar", ArchiveBuilder.tar(entries, compression))).use { it.metadata() }

        shouldThrow<CorruptArchiveException> { ImageArchive.open(ArchiveBuilder.write(dir, "random.tar", Random(5).nextBytes(10_000))) }
        shouldThrow<CorruptArchiveException> { open("empty", mapOf("hello.txt" to "hi".encodeToByteArray())) }.message shouldContain
            "neither manifest.json nor index.json"
        shouldThrow<CorruptArchiveException> { open("bad-json", mapOf("manifest.json" to "[{".encodeToByteArray())) }.message shouldContain
            "manifest.json"
        shouldThrow<CorruptArchiveException> {
            open(
                "bad-index",
                mapOf("oci-layout" to """{"imageLayoutVersion":"1.0.0"}""".encodeToByteArray(), "index.json" to "{}".encodeToByteArray()),
            )
        }.message shouldContain
            "index.json"
        shouldThrow<CorruptArchiveException> {
            open(
                "bad-layout",
                ArchiveBuilder.oci(Saved(image, "app:v1")).apply {
                    put("oci-layout", """{"imageLayoutVersion":"2.0.0"}""".encodeToByteArray())
                },
            )
        }.message shouldContain
            "2.0.0"

        val missingManifest = ArchiveBuilder.oci(Saved(image, "app:v1")).apply { remove(ArchiveBuilder.blob(image.digest)) }
        for (compression in Compression.entries) {
            val error = shouldThrow<CorruptArchiveException> { open("missing-manifest-$compression", missingManifest, compression) }
            error.message shouldContain "blob ${image.digest} missing"
        }

        val legacy = ArchiveBuilder.legacy(Saved(image, "app:v1"))
        val missingLayer = LinkedHashMap(legacy).apply { remove(keys.first { it.endsWith("layer.tar") }) }
        shouldThrow<CorruptArchiveException> { open("missing-layer", missingLayer) }.message shouldContain "layer.tar"
        val missingConfig =
            LinkedHashMap(legacy).apply { remove(keys.first { it.endsWith(".json") && '/' !in it && it != "manifest.json" }) }
        shouldThrow<CorruptArchiveException> { open("missing-config", missingConfig) }.message shouldContain "config"
        val extraLayer =
            ArchiveJson.manifest(legacy.getValue("manifest.json"), "test").map {
                ManifestJsonEntry(it.config, it.repoTags, it.layers + it.layers)
            }
        shouldThrow<CorruptArchiveException> {
            open("layer-count", LinkedHashMap(legacy).apply { put("manifest.json", ArchiveJson.encodeManifest(extraLayer)) })
        }.message shouldContain
            "diff ids"
    }

    @Test
    fun `an archive with too many entries is refused`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val entries = ArchiveBuilder.docker25(Saved(image, "app:v1"))
        (1..50).forEach { entries["filler/$it"] = ByteArray(0) }
        val limited = ArchiveOption.maxEntries(40)
        for (compression in Compression.entries) {
            shouldThrow<CorruptArchiveException> {
                archive(Files.createTempDirectory(dir, "a"), entries, compression, options = arrayOf(limited))
            }.message shouldContain
                "more than 40 entries"
            archive(Files.createTempDirectory(dir, "a"), entries, compression).use { it.metadata().manifest.digest shouldBe image.digest }
        }
        ArchiveSettings.DEFAULT.maxEntries shouldBe 100_000
    }

    @Test
    fun `size caps on metadata`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val huge = ByteArray(5 * 1024 * 1024) { ' '.code.toByte() }.also { "[]".encodeToByteArray().copyInto(it) }
        for (compression in Compression.entries) {
            val entries = ArchiveBuilder.docker25(Saved(image, "app:v1")).apply { put("manifest.json", huge) }
            val error = shouldThrow<CorruptArchiveException> { archive(Files.createTempDirectory(dir, "a"), entries, compression) }
            error.message shouldContain "manifest.json"
        }
        // the JSON read from the decompressed spool of a compressed archive is bounded by maxMetadata
        val small = ArchiveOption.maxMetadata(1024)
        shouldThrow<CorruptArchiveException> {
            archive(dir, ArchiveBuilder.docker25(Saved(image, "app:v1")), Compression.GZIP, options = arrayOf(small)).use {
                it.image().metadata()
            }
        }.message shouldContain
            "metadata"
        archive(
            Files.createTempDirectory(dir, "a"),
            ArchiveBuilder.docker25(Saved(image, "app:v1")),
            Compression.NONE,
            options = arrayOf(small),
        ).use {
            it.metadata().manifest.digest shouldBe image.digest
        }
    }

    // -------------------------------------------------------------------------------------------------------- zstd

    @Test
    fun `zstd windows above the limit are rejected before they are allocated`() {
        val content = "hello zstd".encodeToByteArray()
        val skippable = byteArrayOf(0x50, 0x2a, 0x4d, 0x18, 3, 0, 0, 0, 1, 2, 3)
        val ok = ArchiveBuilder.zstdFrame(content, 20) + skippable + ArchiveBuilder.zstdFrame(content, 22)
        Compression.ZSTD.decompress(ByteArrayInputStream(ok), 4L shl 20).readAllBytes() shouldBe content + content

        val tooLarge = ArchiveBuilder.zstdFrame(content, 20) + ArchiveBuilder.zstdFrame(content, 31)
        shouldThrow<CorruptArchiveException> {
            Compression.ZSTD.decompress(ByteArrayInputStream(tooLarge), Compression.DEFAULT_MAX_ZSTD_WINDOW).readAllBytes()
        }.message shouldContain
            "window"
        // also when the header arrives one byte at a time
        val slow = object : FilterInputStream(ByteArrayInputStream(tooLarge)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1))
        }
        shouldThrow<CorruptArchiveException> { Compression.ZSTD.decompress(slow, 1L shl 20).readAllBytes() }
    }

    @Test
    fun `zstd frame headers - single segments and dictionary ids`() {
        val small = "hello zstd".encodeToByteArray()
        val medium = Random(8).nextBytes(300)
        // a single segment's window is its content size, in a field of 1, 2 (plus 256), 4 or 8 bytes
        for ([content, sizeBytes] in listOf(small to 1, medium to 2, small to 4, small to 8)) {
            val frame = ArchiveBuilder.zstdFrame(content, null, sizeBytes)
            withClue("$sizeBytes bytes") {
                Compression.ZSTD.decompress(ByteArrayInputStream(frame), 1L shl 20).readAllBytes() shouldBe content
            }
        }
        for (sizeBytes in listOf(2, 4, 8)) {
            val huge = ArchiveBuilder.zstdFrame(small, null, sizeBytes, declaredSize = if (sizeBytes == 2) 65_000 else 1L shl 30)
            withClue("$sizeBytes bytes") {
                shouldThrow<CorruptArchiveException> {
                    Compression.ZSTD.decompress(ByteArrayInputStream(huge), 16 * 1024).readAllBytes()
                }.message shouldContain
                    "window"
            }
        }
        // a window descriptor with a content size field: the window counts, not the content size
        val sized = ArchiveBuilder.zstdFrame(small, 20, sizeBytes = 8, declaredSize = small.size.toLong())
        Compression.ZSTD.decompress(ByteArrayInputStream(sized), 1L shl 20).readAllBytes() shouldBe small

        // dictionary ids (which the decoder does not support) are stepped over: the guard checks the window after them
        for (dictionaryBytes in listOf(1, 2, 4)) {
            for (frame in listOf(
                ArchiveBuilder.zstdFrame(small, 20, dictionaryBytes = dictionaryBytes),
                ArchiveBuilder.zstdFrame(small, null, 4, dictionaryBytes),
            )) {
                val guarded = ZstdWindowGuard(ByteArrayInputStream(frame + frame), 1L shl 20).readAllBytes()
                withClue("dictionary id of $dictionaryBytes bytes") { guarded shouldBe frame + frame }
            }
            val tooLarge = ArchiveBuilder.zstdFrame(small, 20) + ArchiveBuilder.zstdFrame(small, 25, dictionaryBytes = dictionaryBytes)
            shouldThrow<CorruptArchiveException> { ZstdWindowGuard(ByteArrayInputStream(tooLarge), 1L shl 20).readAllBytes() }
        }
    }

    @Test
    fun `zstd archives and layers starting with a skippable frame, as pzstd writes them`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val bytes = ArchiveBuilder.pzstd(ArchiveBuilder.tar(ArchiveBuilder.docker25(Saved(image, "app:v1"))))
        Compression.sniff(bytes) shouldBe Compression.ZSTD
        ImageArchive.open(ArchiveBuilder.write(dir, "pzstd.tar.zst", bytes)).use { archive ->
            archive.compression shouldBe Compression.ZSTD
            archive.metadata().manifest.digest shouldBe image.digest
            archive.verify()
        }
        ImageArchive.open(ByteArrayInputStream(bytes)).use { it.metadata().manifest.digest shouldBe image.digest }

        // a layer written that way is a zstd layer, not an uncompressed one
        val tar = ImageBuilder.layer("pzstd", Compression.NONE).bytes
        val layer =
            TestLayer(
                ArchiveBuilder.pzstd(tar),
                Digest.of(tar),
                MediaTypes.OCI_LAYER_TAR_ZSTD,
            )
        val withLayer = ImageBuilder.image(amd64, layers = listOf(layer))
        archive(Files.createTempDirectory(dir, "a"), ArchiveBuilder.oci(Saved(withLayer, "app:v1"))).use { archive ->
            archive.compressionOf(layer.descriptor.digest) shouldBe Compression.ZSTD
            archive.verify()
        }
    }

    @Test
    fun `a zstd archive with a large window is refused under a lower limit`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        val tar = ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")))
        val file = ArchiveBuilder.write(dir, "window.tar.zst", ArchiveBuilder.zstdFrame(tar, 27))
        ImageArchive.open(file).use { it.metadata().manifest.digest shouldBe image.digest }
        val limited = ArchiveOption.maxZstdWindow(64L shl 20)
        shouldThrow<CorruptArchiveException> { ImageArchive.open(file, limited) }.message shouldContain "window"
    }

    @Test
    fun `compression output is deterministic and sniffed by magic bytes`() {
        val data = Random(6).nextBytes(300_000) + ByteArray(300_000)
        for (compression in Compression.entries) {
            val one = compress(data, compression)
            compress(data, compression) shouldBe one
            Compression.sniff(one) shouldBe compression
            compression.decompress(ByteArrayInputStream(one), Compression.DEFAULT_MAX_ZSTD_WINDOW).readAllBytes() shouldBe data
            val streamed = CompressingInputStream(ByteArrayInputStream(data), compression).readAllBytes()
            streamed shouldBe one
        }
        // gzip without name and with modification time 0
        compress(data, Compression.GZIP).copyOfRange(3, 8) shouldBe ByteArray(5)
    }

    private fun compress(data: ByteArray, compression: Compression): ByteArray =
        ByteArrayOutputStream().also { out -> compression.compress(out).use { it.write(data) } }.toByteArray()

    @Test
    fun `multi-member gzip archives are read to the end`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer(mapOf("a.txt" to "x".repeat(100_000)))))
        val tar = ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")))
        val half = tar.size / 2
        val members =
            ArchiveBuilder.compress(tar.copyOf(half), Compression.GZIP) +
                ArchiveBuilder.compress(tar.copyOfRange(half, tar.size), Compression.GZIP)
        ImageArchive.open(ArchiveBuilder.write(dir, "members.tar.gz", members)).use { archive ->
            archive.verify()
            archive.metadata().manifest.digest shouldBe image.digest
        }
        ImageArchive.open(ByteArrayInputStream(members)).use { it.verify() }
    }
}
