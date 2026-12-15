package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class DirTransportTest {
    private val reference = ImageReference("registry.example.com/test:latest")

    private val child = """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}","layers":[]}""".encodeToByteArray()
    private val childDescriptor = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(child), child.size.toLong())

    private val index = (
        """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_INDEX}",""" +
            """"manifests":[{"mediaType":"${MediaTypes.OCI_MANIFEST}","digest":"${childDescriptor.digest}","size":${child.size}}]}"""
        ).encodeToByteArray()
    private val indexDescriptor = Descriptor(MediaTypes.OCI_INDEX, Digest.of(index), index.size.toLong())

    private fun writeIndex(dir: Path) {
        DirImageSink(dir).apply {
            writeManifest(childDescriptor, child)
            writeManifest(indexDescriptor, index)
            finish(reference, indexDescriptor)
        }
    }

    /** Creates a sparse file one byte larger than [ManifestResponse.MAX_SIZE]. */
    private fun oversized(file: Path): Path = file.also {
        RandomAccessFile(it.toFile(), "rw").use { raf -> raf.setLength(ManifestResponse.MAX_SIZE + 1L) }
    }

    @Test
    fun `the version file matches Skopeo byte for byte`(@TempDir dir: Path) {
        writeIndex(dir)

        Files.readString(dir.resolve("version")) shouldBe "Directory Transport Version: 1.1\n"
    }

    @Test
    fun `child manifests of an index are stored as hex manifest json like Skopeo`(@TempDir dir: Path) {
        writeIndex(dir)

        Files.readAllBytes(dir.resolve("${childDescriptor.digest.hex}.manifest.json")) shouldBe child
        Files.exists(dir.resolve(childDescriptor.digest.hex)) shouldBe false
        Files.readAllBytes(dir.resolve("manifest.json")) shouldBe index
    }

    @Test
    fun `child manifests written by Skopeo are read`(@TempDir dir: Path) {
        Files.write(dir.resolve("manifest.json"), index)
        Files.write(dir.resolve("${childDescriptor.digest.hex}.manifest.json"), child)
        Files.writeString(dir.resolve("version"), "Directory Transport Version: 1.1\n")

        val source = DirImageSource(dir)
        source.root() shouldBe indexDescriptor
        source.manifest(childDescriptor) shouldBe child
    }

    @Test
    fun `child manifests written by earlier kirc versions are still read`(@TempDir dir: Path) {
        Files.write(dir.resolve("manifest.json"), index)
        Files.write(dir.resolve(childDescriptor.digest.hex), child)

        DirImageSource(dir).manifest(childDescriptor) shouldBe child
    }

    @Test
    fun `an oversized manifest file is rejected before it is read`(@TempDir dir: Path) {
        Files.write(dir.resolve("manifest.json"), index)
        oversized(dir.resolve(childDescriptor.digest.hex))

        shouldThrow<InvalidManifestException> { DirImageSource(dir).manifest(childDescriptor) }
            .message shouldContain "too large"
    }

    @Test
    fun `an oversized manifest json is rejected before it is read`(@TempDir dir: Path) {
        oversized(dir.resolve("manifest.json"))

        shouldThrow<InvalidManifestException> { DirImageSource(dir).root() }.message shouldContain "too large"
        shouldThrow<InvalidManifestException> { runBlocking { analyzeDirLayout("test", dir, null, 1) } }
    }

    @Test
    fun `a failed child manifest write keeps the previous manifest json`(@TempDir dir: Path) {
        val previous = """{"schemaVersion":2,"previous":true}""".encodeToByteArray()
        Files.write(dir.resolve("manifest.json"), previous)
        // a non-empty directory where the child manifest goes makes its write fail
        Files.createDirectory(dir.resolve("${childDescriptor.digest.hex}.manifest.json")).also {
            Files.writeString(it.resolve("occupied"), "x")
        }

        shouldThrowAny { writeIndex(dir) }

        Files.readAllBytes(dir.resolve("manifest.json")) shouldBe previous
        Files.exists(dir.resolve("version")) shouldBe false
        Files.list(dir).use { files -> files.filter { it.fileName.toString().endsWith(".part") }.count() } shouldBe 0L
    }

    @Test
    fun `manifests, version and blobs honour the umask like Skopeo and the oci transport`(@TempDir dir: Path) {
        assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews(), "needs POSIX permissions")
        val expected = Files.getPosixFilePermissions(Files.createFile(dir.resolve("probe")))
        assumeTrue(expected != PosixFilePermissions.fromString("rw-------"), "umask 077 cannot tell the difference")
        val image = dir.resolve("image")
        val blob = "blob".encodeToByteArray()

        DirImageSink(image).writeBlob(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(blob), 4), blob.inputStream())
        writeIndex(image)

        for (name in listOf("manifest.json", "version", "${childDescriptor.digest.hex}.manifest.json", Digest.of(blob).hex)) {
            withClue(name) { Files.getPosixFilePermissions(image.resolve(name)) shouldBe expected }
        }
    }

    @Test
    fun `rewriting a dir image keeps the permissions of its existing files`(@TempDir dir: Path) {
        assumeTrue("posix" in dir.fileSystem.supportedFileAttributeViews(), "needs POSIX permissions")
        writeIndex(dir)
        val manifest = dir.resolve("manifest.json")
        Files.setPosixFilePermissions(manifest, PosixFilePermissions.fromString("rw-r-----"))

        writeIndex(dir)

        Files.getPosixFilePermissions(manifest) shouldBe PosixFilePermissions.fromString("rw-r-----")
    }
}
