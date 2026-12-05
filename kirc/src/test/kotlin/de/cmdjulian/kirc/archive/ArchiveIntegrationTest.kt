package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Tag
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Tag as JUnitTag

/** Import and export against real registries: auth {anonymous, basic, token} x {registry:2, registry:3, zot}. */
@JUnitTag("integration")
@Timeout(180)
class ArchiveIntegrationTest {
    @BeforeEach
    fun registriesRunning() = IntegrationRegistries.assumeAvailable()

    private val arm64 = Platform("linux", "arm64")

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `export in every format, import again, digests consistent`(target: Target, @TempDir dir: Path) {
        target.client().use { client ->
            val images = client.images()
            val image = ImageBuilder.multiPlatform()
            val reference = target.repository("archive").withTag(Tag("v1"))
            images.push(reference, image.source())

            // all platforms: the index survives a round trip in the OCI based formats
            for ([format, compression] in listOf(ArchiveFormat.DOCKER_25 to Compression.GZIP, ArchiveFormat.OCI to Compression.ZSTD)) {
                val file = dir.resolve("all-$format.tar")
                val exported = images.export(listOf(reference), file, format, compression, PlatformFilter.all()).single()
                exported.digest shouldBe image.digest
                val copy = target.repository("archive-$format".lowercase()).withTag(Tag("v1"))
                ImageArchive.open(file).use { archive ->
                    archive.repoTags().shouldContainExactly(reference.familiarString)
                    images.push(copy, archive.source()).digest shouldBe image.digest
                }
                images.manifestDigest(copy) shouldBe image.digest
            }

            // one platform in the pre-25 format: the generated manifest has the same config and layers
            val legacy = dir.resolve("arm64-legacy.tar.gz")
            images.export(listOf(reference), legacy, ArchiveFormat.LEGACY, Compression.GZIP, PlatformFilter.single(arm64))
            (val originalConfig = config, val originalLayers = layers) =
                ImageManifest.parse(
                    client.manifest(reference.repositoryRef.withDigest(images.resolve(reference, arm64).manifestDigest)).bytes(),
                )
            val copy = target.repository("archive-legacy").withTag(Tag("v1"))
            val pushed = images.push(copy, legacy)
            (val generatedConfig = config, val generatedLayers = layers) = ImageManifest.parse(client.manifest(copy).bytes())
            generatedConfig.digest shouldBe originalConfig.digest
            generatedLayers.map(Descriptor::digest) shouldBe originalLayers.map(Descriptor::digest)
            images.resolve(copy, arm64).manifestDigest shouldBe pushed.digest
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `uncompressed docker save layers are compressed on push and pull back`(target: Target, @TempDir dir: Path) {
        target.client().use { client ->
            val images = client.images()
            val image =
                ImageBuilder.image(
                    Platform("linux", "amd64"),
                    layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")),
                    docker = true,
                )
            val archive =
                Files.write(
                    dir.resolve("legacy.tar.zst"),
                    ArchiveBuilder.tar(ArchiveBuilder.legacy(Saved(image, "app:v1")), Compression.ZSTD),
                )
            for (compression in listOf(Compression.GZIP, Compression.ZSTD)) {
                val reference = target.repository("legacy-${compression.name.lowercase()}").withTag(Tag("v1"))
                val pushed = images.push(reference, archive, compression)
                val layout = dir.resolve("pulled-$compression")
                val pulled = images.pull(reference, layout, PlatformFilter.all())
                pulled.digest shouldBe pushed.digest
                (val mediaType, val config, val layers) = ImageManifest.parse(
                    Files.readAllBytes(layout.resolve("blobs/sha256/${pushed.digest.hex}")),
                )
                mediaType shouldBe (if (compression == Compression.GZIP) MediaTypes.DOCKER_MANIFEST else MediaTypes.OCI_MANIFEST)
                val diffIdsOfConfig =
                    ImageConfig.parse(Files.readAllBytes(layout.resolve("blobs/sha256/${config.digest.hex}"))).rootfs.diffIds
                val diffIds =
                    layers.map { Digest.of(ArchiveBuilder.decompress(Files.readAllBytes(layout.resolve("blobs/sha256/${it.digest.hex}")))) }
                diffIds shouldBe diffIdsOfConfig

                // pushed again: compressed again (deterministically), so the digest stays
                images.push(reference, archive, compression).digest shouldBe pushed.digest
            }
        }
    }

    companion object {
        @JvmStatic
        fun targets(): List<Target> = Target.entries
    }
}
