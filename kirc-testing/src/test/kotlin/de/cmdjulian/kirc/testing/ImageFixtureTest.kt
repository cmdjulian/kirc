package de.cmdjulian.kirc.testing

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class ImageFixtureTest {
    @Test
    fun `layers are gzip compressed tars whose digests are the config's diff ids`() {
        val image = ImageFixture.builder().platform("linux/arm64").layers(2).layerSize(3000).file("etc/motd", "hello\n").label("a", "b").cmd("/bin/sh").build()
        val manifest = ImageManifest.parse(image.manifestBytes())
        val config = ImageConfig.parse(image.blobBytes(manifest.config.digest))

        assertThat(image.root().mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
        assertThat(image.root().platform).isEqualTo(Platform("linux", "arm64"))
        assertThat(config.platform).isEqualTo(Platform("linux", "arm64"))
        assertThat(config.config!!.labels).containsEntry("a", "b")
        assertThat(config.config!!.cmd).containsExactly("/bin/sh")
        assertThat(manifest.layers).hasSize(3).allSatisfy { assertThat(it.mediaType).isEqualTo(MediaTypes.OCI_LAYER_TAR_GZIP) }
        val tars = manifest.layers.map { GZIPInputStream(image.blobBytes(it.digest).inputStream()).readAllBytes() }
        assertThat(config.rootfs.diffIds).isEqualTo(tars.map { Digest.of(it) })
        assertThat(image.blobBytes(manifest.config.digest).decodeToString()).contains(""""rootfs":{"type":"layers","diff_ids":[""")
        assertThat(image.blobDigests()).containsExactlyInAnyOrderElementsOf(manifest.layers.map { it.digest } + manifest.config.digest)

        val entries = tars.map { tar ->
            TarArchiveInputStream(tar.inputStream()).use { input ->
                val entry = input.nextEntry
                assertThat(input.nextEntry).isNull()
                entry.name to entry.size
            }
        }
        assertThat(entries).containsExactly("fixture/layer-0.bin" to 3000L, "fixture/layer-1.bin" to 3000L, "etc/motd" to 6L)
        TarArchiveInputStream(tars.last().inputStream()).use { input ->
            input.nextEntry
            assertThat(input.readAllBytes().decodeToString()).isEqualTo("hello\n")
        }
    }

    @Test
    fun `a seed makes images reproducible, without one they differ`() {
        assertThat(ImageFixture.builder().seed(7).build().digest).isEqualTo(ImageFixture.builder().seed(7).build().digest)
        assertThat(ImageFixture.builder().seed(7).build().digest).isNotEqualTo(ImageFixture.builder().seed(8).build().digest)
        assertThat(ImageFixture.random().digest).isNotEqualTo(ImageFixture.random().digest)
    }

    @Test
    fun `indexes list their images with platforms and serve all their content`() {
        val index = ImageFixture.multiPlatform("linux/amd64", "linux/arm64", "linux/arm/v7")
        val parsed = ImageIndex.parse(index.manifestBytes())

        assertThat(index.root().mediaType).isEqualTo(MediaTypes.OCI_INDEX)
        assertThat(parsed.manifests.map { it.platform!!.format() }).containsExactly("linux/amd64", "linux/arm64", "linux/arm/v7")
        assertThat(index.images().map { it.digest }).isEqualTo(parsed.manifests.map { it.digest })
        index.images().forEach { image ->
            assertThat(index.manifest(image.root())).isEqualTo(image.manifestBytes())
            val manifest = ImageManifest.parse(image.manifestBytes())
            assertThat(image.blobDigests()).containsExactlyInAnyOrderElementsOf(manifest.layers.map { it.digest } + manifest.config.digest)
            assertThat(index.blobDigests()).containsAll(image.blobDigests())
        }
        assertThat(index.blobDigests()).hasSize(6)

        val docker = ImageFixture.index(ImageFixture.builder().docker(true).build(), ImageFixture.builder().docker(true).platform(Platform.LINUX_ARM64).build())
        assertThat(docker.root().mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST_LIST)
        assertThat(ImageManifest.parse(docker.images().first().manifestBytes()).layers.map { it.mediaType }).containsOnly(MediaTypes.DOCKER_LAYER_GZIP)
    }

    @Test
    fun `long file paths and copies of the blob digests`() {
        val path = "deep/".repeat(30) + "file.txt"
        val image = ImageFixture.builder().layers(0).file(path, "x").build()
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        TarArchiveInputStream(GZIPInputStream(image.blobBytes(layer.digest).inputStream())).use {
            assertThat(it.nextEntry.name).isEqualTo(path)
        }

        val digests = image.blobDigests()
        (digests as MutableSet<Digest>).clear()
        assertThat(image.blobDigests()).hasSize(2)
    }

    @Test
    fun `invalid options are rejected`() {
        assertThatThrownBy { ImageFixture.builder().layers(-1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ImageFixture.builder().file("/etc/motd", "x") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ImageFixture.index(emptyList()) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
