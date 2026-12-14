package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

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

    @Test
    fun `the version file matches Skopeo byte for byte`(@TempDir dir: Path) {
        writeIndex(dir)

        Files.readString(dir.resolve("version")) shouldBe "Directory Transport Version: 1.1\n"
    }
}
