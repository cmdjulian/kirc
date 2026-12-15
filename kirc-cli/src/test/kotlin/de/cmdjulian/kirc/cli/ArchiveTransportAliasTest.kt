package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

/** `docker-archive:` and `oci-archive:` are the skopeo spellings of `archive:` with a fixed archive format. */
class ArchiveTransportAliasTest {
    @Test
    fun `docker-archive parses as an archive in Docker 25 format`() {
        val archive = parseImageLocation("docker-archive:/tmp/app.tar").shouldBeInstanceOf<ImageLocation.Archive>()
        archive.path shouldBe Path.of("/tmp/app.tar")
        archive.tag shouldBe null
        archive.format shouldBe ArchiveFormat.DOCKER_25

        val relative = parseImageLocation("docker-archive:app.tar", isDestination = true)
            .shouldBeInstanceOf<ImageLocation.Archive>()
        relative.path shouldBe Path.of("app.tar")

        val tagged = parseImageLocation("docker-archive:/tmp/app.tar:app:1").shouldBeInstanceOf<ImageLocation.Archive>()
        tagged.path shouldBe Path.of("/tmp/app.tar")
        tagged.tag shouldBe "app:1"

        val stdio = parseImageLocation("docker-archive:-", isDestination = true).shouldBeInstanceOf<ImageLocation.Archive>()
        stdio.path shouldBe Path.of("-")
        stdio.format shouldBe ArchiveFormat.DOCKER_25
    }

    @Test
    fun `oci-archive parses as an archive in OCI format`() {
        val archive = parseImageLocation("oci-archive:/tmp/app.tar").shouldBeInstanceOf<ImageLocation.Archive>()
        archive.path shouldBe Path.of("/tmp/app.tar")
        archive.format shouldBe ArchiveFormat.OCI

        val stdio = parseImageLocation("oci-archive:-", isDestination = true).shouldBeInstanceOf<ImageLocation.Archive>()
        stdio.path shouldBe Path.of("-")
        stdio.format shouldBe ArchiveFormat.OCI
    }

    @Test
    fun `plain archive keeps no fixed format`() {
        parseImageLocation("archive:/tmp/app.tar").shouldBeInstanceOf<ImageLocation.Archive>().format shouldBe null
    }

    @Test
    fun `archive aliases reject an empty path and bzip2 destinations`() {
        shouldThrow<InvalidRequestException> { parseImageLocation("docker-archive:") }
        shouldThrow<InvalidRequestException> { parseImageLocation("oci-archive:") }
        shouldThrow<InvalidRequestException> { parseImageLocation("oci-archive:/tmp/app.tar.bz2", isDestination = true) }
    }

    @Test
    fun `copy to oci-archive writes a plain OCI archive and docker-archive a Docker 25 one`(@TempDir dir: Path): Unit = runBlocking {
        val layout = createMinimalOciLayout(dir.resolve("layout"))
        val ociTar = dir.resolve("oci.tar")
        val dockerTar = dir.resolve("docker.tar")

        CopyCommand().parse(listOf("-q", "oci:$layout", "oci-archive:$ociTar"))
        CopyCommand().parse(listOf("-q", "oci:$layout", "docker-archive:$dockerTar"))

        val ociEntries = tarEntries(ociTar)
        ociEntries shouldContain "index.json"
        ociEntries shouldNotContain "manifest.json"
        tarEntries(dockerTar) shouldContain "manifest.json"
    }

    @Test
    fun `copy reads a docker-archive source from the local file`(@TempDir dir: Path): Unit = runBlocking {
        val layout = createMinimalOciLayout(dir.resolve("layout"))
        val tar = dir.resolve("app.tar")
        val dest = dir.resolve("dest")
        CopyCommand().parse(listOf("-q", "oci:$layout", "archive:$tar"))

        CopyCommand().parse(listOf("-q", "docker-archive:$tar", "dir:$dest"))

        Files.isRegularFile(dest.resolve("manifest.json")) shouldBe true
    }

    @Test
    fun `copy rejects a --format that contradicts the archive transport`(@TempDir dir: Path): Unit = runBlocking {
        val layout = createMinimalOciLayout(dir.resolve("layout"))
        val error = shouldThrow<UsageError> {
            CopyCommand().parse(listOf("-q", "--format", "legacy", "oci:$layout", "oci-archive:${dir.resolve("o.tar")}"))
        }
        error.message shouldContain "contradicts oci-archive:"
    }

    private fun tarEntries(tar: Path): List<String> = TarArchiveInputStream(Files.newInputStream(tar)).use { input ->
        generateSequence { input.nextEntry }.map { it.name.removePrefix("./") }.toList()
    }

    private fun createMinimalOciLayout(dir: Path): Path {
        val blobsDir = dir.resolve("blobs/sha256")
        Files.createDirectories(blobsDir)
        val layerBytes = ByteArrayOutputStream().also { raw ->
            GZIPOutputStream(raw).use { it.write("hello".toByteArray()) }
        }.toByteArray()
        val layerDigest = Digest.of(layerBytes)
        Files.write(blobsDir.resolve(layerDigest.hex), layerBytes)

        val configBytes = ImageConfig(architecture = "amd64", os = "linux").encode()
        val configDigest = Digest.of(configBytes)
        Files.write(blobsDir.resolve(configDigest.hex), configBytes)

        val manifestBytes = ImageManifest(
            schemaVersion = 2,
            mediaType = MediaTypes.OCI_MANIFEST,
            config = Descriptor(MediaTypes.OCI_CONFIG, configDigest, configBytes.size.toLong()),
            layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, layerDigest, layerBytes.size.toLong())),
        ).encode()
        val manifestDigest = Digest.of(manifestBytes)
        Files.write(blobsDir.resolve(manifestDigest.hex), manifestBytes)

        val indexBytes = ImageIndex(
            mediaType = MediaTypes.OCI_INDEX,
            manifests = listOf(
                Descriptor(
                    MediaTypes.OCI_MANIFEST,
                    manifestDigest,
                    manifestBytes.size.toLong(),
                    annotations = mapOf("org.opencontainers.image.ref.name" to "1"),
                ),
            ),
        ).encode()
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.write(dir.resolve("index.json"), indexBytes)
        return dir
    }
}
