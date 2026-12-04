package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.image.ExportOptions
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.PullOptions
import de.cmdjulian.kirc.image.PushOptions
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import java.nio.file.Files
import java.nio.file.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/** Import and export against real registries: auth {anonymous, basic, token} x {registry:2, registry:3, zot}. */
@Tag("integration")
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
            val reference = target.repository("archive").withTag("v1")
            images.push(reference, image.source())

            // all platforms: the index survives a round trip in the OCI based formats
            for ((format, compression) in listOf(ArchiveFormat.DOCKER_25 to Compression.GZIP, ArchiveFormat.OCI to Compression.ZSTD)) {
                val file = dir.resolve("all-$format.tar")
                val options = ExportOptions.builder().format(format).compression(compression).platforms(PlatformFilter.all()).build()
                val exported = images.export(listOf(reference), file, options).single()
                assertThat(exported.digest).isEqualTo(image.digest)
                val copy = target.repository("archive-$format".lowercase()).withTag("v1")
                ImageArchive.open(file).use { archive ->
                    assertThat(archive.repoTags()).containsExactly(reference.familiarString)
                    assertThat(images.push(copy, archive.source()).digest).isEqualTo(image.digest)
                }
                assertThat(images.manifestDigest(copy)).isEqualTo(image.digest)
            }

            // one platform in the pre-25 format: the generated manifest has the same config and layers
            val legacy = dir.resolve("arm64-legacy.tar.gz")
            val options = ExportOptions.builder().format(ArchiveFormat.LEGACY).compression(Compression.GZIP).platforms(PlatformFilter.single(arm64)).build()
            images.export(listOf(reference), legacy, options)
            val original = ImageManifest.parse(client.manifest(reference.repositoryRef.withDigest(images.resolve(reference, arm64).manifestDigest)).bytes())
            val copy = target.repository("archive-legacy").withTag("v1")
            val pushed = images.push(copy, legacy)
            val generated = ImageManifest.parse(client.manifest(copy).bytes())
            assertThat(generated.config.digest).isEqualTo(original.config.digest)
            assertThat(generated.layers.map { it.digest }).isEqualTo(original.layers.map { it.digest })
            assertThat(images.resolve(copy, arm64).manifestDigest).isEqualTo(pushed.digest)
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `uncompressed docker save layers are compressed on push and pull back`(target: Target, @TempDir dir: Path) {
        target.client().use { client ->
            val images = client.images()
            val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")), docker = true)
            val archive = Files.write(dir.resolve("legacy.tar.zst"), ArchiveBuilder.tar(ArchiveBuilder.legacy(Saved(image, "app:v1")), Compression.ZSTD))
            for (compression in listOf(Compression.GZIP, Compression.ZSTD)) {
                val reference = target.repository("legacy-${compression.name.lowercase()}").withTag("v1")
                val pushed = images.push(reference, archive, PushOptions.builder().layerCompression(compression).build())
                val layout = dir.resolve("pulled-$compression")
                val pulled = images.pull(reference, layout, PullOptions.builder().platforms(PlatformFilter.all()).build())
                assertThat(pulled.digest).isEqualTo(pushed.digest)
                val manifest = ImageManifest.parse(Files.readAllBytes(layout.resolve("blobs/sha256/${pushed.digest.hex}")))
                assertThat(manifest.mediaType).isEqualTo(if (compression == Compression.GZIP) MediaTypes.DOCKER_MANIFEST else MediaTypes.OCI_MANIFEST)
                val config = ImageConfig.parse(Files.readAllBytes(layout.resolve("blobs/sha256/${manifest.config.digest.hex}")))
                val diffIds = manifest.layers.map { Digest.of(ArchiveBuilder.decompress(Files.readAllBytes(layout.resolve("blobs/sha256/${it.digest.hex}")))) }
                assertThat(diffIds).isEqualTo(config.rootfs.diffIds)

                // pushed again: compressed again (deterministically), so the digest stays
                assertThat(images.push(reference, archive, PushOptions.builder().layerCompression(compression).build()).digest).isEqualTo(pushed.digest)
            }
        }
    }

    companion object {
        @JvmStatic
        fun targets(): List<Target> = Target.entries
    }
}
