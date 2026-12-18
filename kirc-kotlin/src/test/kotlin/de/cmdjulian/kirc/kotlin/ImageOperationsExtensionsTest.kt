package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.RecordingTransport
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RelativeReference
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The named-argument extensions against a mock registry: every call shape (no options, which resolves to the member,
 * named options, trailing progress lambda) compiles to the intended function, and every argument reaches the core as
 * its option.
 */
@Timeout(60)
class ImageOperationsExtensionsTest {
    private val registry = FakeRegistry()
    private val client = registry.client()
    private val images = client.images()
    private val amd64 = Platform("linux", "amd64")
    private val events = CopyOnWriteArrayList<ProgressEvent>()
    private val listener = ProgressListener { events += it }

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    @Test
    fun `pull - no options, named options, trailing lambda`(@TempDir dir: Path) {
        // with this machine's platform, which the pulls without platforms select (darwin/arm64 on a Mac)
        val image = ImageBuilder.multiPlatformWithHost(attestations = false)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")

        // the member: the image for this machine
        images.pull(reference, dir.resolve("member")).manifests shouldHaveSize 1
        images.pull(reference, dir.resolve("all"), platforms = PlatformFilter.all()).manifests shouldHaveSize image.manifests.size
        images.pull(
            registry.reference("app:v1"),
            dir.resolve("amd64"),
            platforms = PlatformFilter.matching(amd64, Platform("linux", "arm64")),
            parallelism = 1,
        )
            .manifests shouldHaveSize 3
        images.pull(reference, dir.resolve("lambda")) { events += it }
        events.map { it.kind }.shouldContain(ProgressEvent.Kind.COMPLETED)

        events.clear()
        images.pull(registry.reference("app:v1"), ImageSink.ociLayout(dir.resolve("sink")), progress = listener).manifests shouldHaveSize 1
        images.pull(reference, ImageSink.ociLayout(dir.resolve("sink2")), platforms = PlatformFilter.all()) {
            events += it
        }.manifests shouldHaveSize
            image.manifests.size
        events.shouldNotBeEmpty()
    }

    @Test
    fun `pull with parallelism 1 downloads one blob at a time`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..4).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        registry.maxBlobGetsInFlight.set(0)

        images.pull(registry.reference("app:v1"), dir, parallelism = 1)

        registry.maxBlobGetsInFlight.get() shouldBe 1
    }

    @Test
    fun `push - with and without reference, mountFrom, trailing lambda`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("base", image, "v1")
        val layout = image.writeLayout(dir.resolve("layout"))

        images.push(registry.reference("member:v1"), layout).digest shouldBe image.digest
        images.push(registry.reference("mounted:v1"), layout, mountFrom = registry.repository("base"), progress = listener)
        events.map { it.kind }.shouldContain(ProgressEvent.Kind.MOUNTED)

        events.clear()
        images.push(registry.reference("lambda:v1"), layout) { events += it }
        events.shouldNotBeEmpty()
        images.push(registry.reference("source:v1"), image.source(), parallelism = 1).digest shouldBe image.digest
        images.push(registry.reference("source2:v1"), image.source()) { events += it }.digest shouldBe image.digest
    }

    @Test
    fun `push of an archive with layerCompression and without reference`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("plain", Compression.NONE)))
        registry.put("plain", image, "v1")
        val archive = dir.resolve("plain.tar")
        images.export(registry.reference("plain:v1"), archive, format = ArchiveFormat.DOCKER_25)

        // pushed to the repository tag of the archive's image
        images.push(archive, layerCompression = Compression.ZSTD).reference shouldBe registry.reference("plain:v1")

        val bytes = registry.manifest("plain", "v1").shouldNotBeNull().bytes
        ImageManifest.parse(bytes).layers.single().mediaType shouldContain "zstd"
        images.push(registry.reference("gzip:v1"), archive, layerCompression = Compression.GZIP)
        ImageManifest.parse(registry.manifest("gzip", "v1")!!.bytes).layers.single().mediaType shouldContain "gzip"
    }

    @Test
    fun `copy - referrers, mount and destinationClient`() {
        val image = ImageBuilder.image(amd64)
        registry.referrersApi = true
        registry.put("src", image, "v1")
        val signature = ImageBuilder.artifact(image.root, "application/vnd.example.signature")
        registry.put("src", signature, null)

        images.copy(registry.reference("src:v1"), registry.reference("plain:v1"))
        registry.manifest("plain", signature.digest.toString()) shouldBe null

        images.copy(registry.reference("src:v1"), registry.reference("signed:v1"), referrers = true, progress = listener)
        registry.manifest("signed", signature.digest.toString()).shouldNotBeNull()
        events.map { it.kind }.shouldContain(ProgressEvent.Kind.MOUNTED)

        events.clear()
        images.copy(registry.reference("src:v1"), registry.reference("uploaded:v1"), mount = false) { events += it }
        events.map { it.kind }.shouldNotContain(ProgressEvent.Kind.MOUNTED)
        events.map { it.kind }.shouldContain(ProgressEvent.Kind.COMPLETED)

        FakeRegistry().use { other ->
            RecordingTransport().use { transport ->
                other.client { transport(transport) }.use { destination ->
                    images.copy(
                        registry.reference("src:v1"),
                        other.reference("app:v1"),
                        destinationClient = destination,
                        platforms = PlatformFilter.all(),
                    )
                }
                transport.threads.shouldNotBeEmpty()
            }
            other.manifest("app", "v1").shouldNotBeNull()
        }
    }

    @Test
    fun `export - single, several, to a stream, format and compression`(@TempDir dir: Path) {
        registry.put("a", ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("a"))), "v1")
        registry.put("b", ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("b"))), "v1")
        val a = registry.reference("a:v1")
        val b = registry.reference("b:v1")

        images.export(a, dir.resolve("member.tar"))
        ImageArchive.open(dir.resolve("member.tar")).use { it.format shouldBe ArchiveFormat.DOCKER_25 }

        images.export(a, dir.resolve("oci.tar.gz"), format = ArchiveFormat.OCI, compression = Compression.GZIP)
        ImageArchive.open(dir.resolve("oci.tar.gz")).use { archive ->
            archive.format shouldBe ArchiveFormat.OCI
            archive.compression shouldBe Compression.GZIP
        }

        images.export(a, dir.resolve("lambda.tar")) { events += it }
        events.shouldNotBeEmpty()

        images.export(listOf(a, b), dir.resolve("refs.tar"), compression = Compression.ZSTD) shouldHaveSize 2
        images.export(listOf(a, b), dir.resolve("names.tar")) shouldHaveSize 2
        ImageArchive.open(dir.resolve("names.tar")).use { it.images() shouldHaveSize 2 }

        val output = ByteArrayOutputStream()
        images.export(a, output, format = ArchiveFormat.LEGACY)
        output.size() shouldBeGreaterThan 0
        ByteArrayOutputStream().also { images.export(a, it, platforms = PlatformFilter.all()) }.size() shouldBeGreaterThan 0
        ByteArrayOutputStream().also { images.export(listOf(a, b), it) { event -> events += event } }.size() shouldBeGreaterThan 0
        ByteArrayOutputStream().also { images.export(listOf(a, b), it, compression = Compression.GZIP) }.size() shouldBeGreaterThan 0

        val savedPath = dir.resolve("saved-rel.tar")
        images.export(a, savedPath, savedAs = RelativeReference.parse("local/a:v2"))
        ImageArchive.open(savedPath).use { it.repoTags() shouldBe listOf("local/a:v2") }

        val savedImgPath = dir.resolve("saved-img.tar")
        images.export(a, savedImgPath, savedAs = ImageReference.parse("ghcr.io/org/a:v3"))
        ImageArchive.open(savedImgPath).use { it.repoTags() shouldBe listOf("ghcr.io/org/a:v3") }

        val savedOut = ByteArrayOutputStream()
        images.export(a, savedOut, savedAs = RelativeReference.parse("local/stream:v4"))
        ImageArchive.open(ByteArrayInputStream(savedOut.toByteArray())).use { it.repoTags() shouldBe listOf("local/stream:v4") }

        val savedImgOut = ByteArrayOutputStream()
        images.export(a, savedImgOut, savedAs = ImageReference.parse("docker.io/library/stream:v5"))
        ImageArchive.open(ByteArrayInputStream(savedImgOut.toByteArray())).use { it.repoTags() shouldBe listOf("stream:v5") }
    }

    @Test
    fun `ImageArchive open with named arguments`(@TempDir dir: Path) {
        registry.put("a", ImageBuilder.image(amd64), "v1")
        val file = dir.resolve("a.tar")
        images.export(registry.reference("a:v1"), file)

        ImageArchive.open(file).use { it.images() shouldHaveSize 1 }
        ImageArchive.open(file, verifyDiffIds = true, maxZstdWindow = 1L shl 20, maxMetadata = 1L shl 20).use {
            it.images() shouldHaveSize 1
        }
        shouldThrow<CorruptArchiveException> { ImageArchive.open(file, maxEntries = 1) }.message shouldContain "entries"
        shouldThrow<IllegalArgumentException> { ImageArchive.open(file, maxEntries = 0) }

        val bytes = Files.readAllBytes(file)
        ImageArchive.open(ByteArrayInputStream(bytes), maxMetadata = 1L shl 20).use { it.images() shouldHaveSize 1 }
        shouldThrow<CorruptArchiveException> { ImageArchive.open(ByteArrayInputStream(bytes), maxEntries = 1) }
    }

    @Test
    fun `defaults add no option`(@TempDir dir: Path) {
        registry.put("app", ImageBuilder.image(amd64), "v1")
        // referrers = false and mount = true are the defaults: passing them explicitly is no conflict
        images.copy(registry.reference("app:v1"), registry.reference("copy:v1"), referrers = false, mount = true, platforms = null)
        images.pull(registry.reference("app:v1"), dir, platforms = null, parallelism = null, progress = null)
        events.shouldBeEmpty()
    }
}
