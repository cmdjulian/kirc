package de.cmdjulian.kirc.testing

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.Test
import java.util.zip.GZIPInputStream

class ImageFixtureTest {
    @Test
    fun `layers are gzip compressed tars whose digests are the config's diff ids`() {
        val image =
            ImageFixture.builder().platform(Platform.parse("linux/arm64")).layers(2).layerSize(3000).file("etc/motd", "hello\n").label(
                "a",
                "b",
            ).cmd(
                "/bin/sh",
            ).build()
        (val configDescriptor = config, val layers) = ImageManifest.parse(image.manifestBytes())
        val config = ImageConfig.parse(image.blobBytes(configDescriptor.digest))

        image.root().mediaType shouldBe MediaTypes.OCI_MANIFEST
        image.root().platform shouldBe Platform("linux", "arm64")
        config.platform shouldBe Platform("linux", "arm64")
        config.config!!.labels.shouldContain("a", "b")
        config.config!!.cmd.shouldContainExactly("/bin/sh")
        layers.shouldHaveSize(3).forAll { it.mediaType shouldBe MediaTypes.OCI_LAYER_TAR_GZIP }
        val tars = layers.map { GZIPInputStream(image.blobBytes(it.digest).inputStream()).readAllBytes() }
        config.rootfs.diffIds shouldBe tars.map { Digest.of(it) }
        image.blobBytes(configDescriptor.digest).decodeToString() shouldContain """"rootfs":{"type":"layers","diff_ids":["""
        image.blobDigests() shouldContainExactlyInAnyOrder layers.map { it.digest } + configDescriptor.digest

        val entries = tars.map { tar ->
            TarArchiveInputStream(tar.inputStream()).use { input ->
                val entry = input.nextEntry
                input.nextEntry.shouldBeNull()
                entry.name to entry.size
            }
        }
        entries.shouldContainExactly("fixture/layer-0.bin" to 3000L, "fixture/layer-1.bin" to 3000L, "etc/motd" to 6L)
        TarArchiveInputStream(tars.last().inputStream()).use { input ->
            input.nextEntry
            input.readAllBytes().decodeToString() shouldBe "hello\n"
        }
    }

    @Test
    fun `the config carries the whole platform, os features included`() {
        val platform = Platform("windows", "amd64", null, "10.0.20348.1", listOf("win32k"))
        val image = ImageFixture.builder().platform(platform).build()
        val config = ImageConfig.parse(image.blobBytes(ImageManifest.parse(image.manifestBytes()).config.digest))

        image.root().platform shouldBe platform
        config.platform shouldBe image.root().platform
        config.osFeatures.shouldContainExactly("win32k")
    }

    @Test
    fun `a seed makes images reproducible, without one they differ`() {
        ImageFixture.builder().seed(7).build().digest shouldBe ImageFixture.builder().seed(7).build().digest
        ImageFixture.builder().seed(7).build().digest shouldNotBe ImageFixture.builder().seed(8).build().digest
        ImageFixture.random().digest shouldNotBe ImageFixture.random().digest
    }

    @Test
    fun `indexes list their images with platforms and serve all their content`() {
        val index = ImageFixture.multiPlatform(Platform.parse("linux/amd64"), Platform.parse("linux/arm64"), Platform.parse("linux/arm/v7"))
        val parsed = ImageIndex.parse(index.manifestBytes())

        index.root().mediaType shouldBe MediaTypes.OCI_INDEX
        parsed.manifests.map { it.platform!!.format() }.shouldContainExactly("linux/amd64", "linux/arm64", "linux/arm/v7")
        index.images().map { it.digest } shouldBe parsed.manifests.map { it.digest }
        index.images().forEach { image ->
            index.manifest(image.root()) shouldBe image.manifestBytes()
            (val layers, val config) = ImageManifest.parse(image.manifestBytes())
            image.blobDigests() shouldContainExactlyInAnyOrder layers.map { it.digest } + config.digest
            index.blobDigests() shouldContainAll image.blobDigests()
        }
        index.blobDigests() shouldHaveSize 6

        val docker =
            ImageFixture.index(
                ImageFixture.builder().docker(true).build(),
                ImageFixture.builder().docker(true).platform(Platform.LINUX_ARM64).build(),
            )
        docker.root().mediaType shouldBe MediaTypes.DOCKER_MANIFEST_LIST
        ImageManifest.parse(docker.images().first().manifestBytes()).layers.map { it.mediaType }.shouldContainOnly(
            MediaTypes.DOCKER_LAYER_GZIP,
        )
    }

    @Test
    fun `long file paths and copies of the blob digests`() {
        val path = "deep/".repeat(30) + "file.txt"
        val image = ImageFixture.builder().layers(0).file(path, "x").build()
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        TarArchiveInputStream(GZIPInputStream(image.blobBytes(layer.digest).inputStream())).use {
            it.nextEntry.name shouldBe path
        }

        val digests = image.blobDigests()
        (digests as MutableSet<Digest>).clear()
        image.blobDigests() shouldHaveSize 2
    }

    @Test
    fun `config hook customizes container config while keeping manifest and digest consistent`() {
        val image = ImageFixture.builder()
            .layers(0)
            .label("org.example", "1")
            .config { it.copy(user = "1000:1000", env = it.env + "FOO=bar", workingDir = "/app") }
            .build()
        val manifest = ImageManifest.parse(image.manifestBytes())
        val configBytes = image.blobBytes(manifest.config.digest)
        Digest.of(configBytes) shouldBe manifest.config.digest
        val parsed = ImageConfig.parse(configBytes).config!!
        parsed.user shouldBe "1000:1000"
        parsed.env.shouldContainAll("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", "FOO=bar")
        parsed.workingDir shouldBe "/app"
        parsed.labels.shouldContain("org.example", "1")
    }

    @Test
    fun `invalid options are rejected`() {
        shouldThrow<IllegalArgumentException> { ImageFixture.builder().layers(-1) }
        shouldThrow<IllegalArgumentException> { ImageFixture.builder().file("/etc/motd", "x") }
        shouldThrow<IllegalArgumentException> { ImageFixture.index(emptyList()) }
    }
}
