package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A malformed manifest or config blob inside an archive is documented to surface as [CorruptArchiveException]
 * (`ImageArchive.open` / `ArchiveImage.metadata`), but `Reader.wrapInvalid` only wraps the lazy-parsing constructors.
 */
class ArchiveLazyParseCorruptTest {
    private fun layout(blobs: Map<Digest, ByteArray>, root: Descriptor): LinkedHashMap<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        entries["oci-layout"] = """{"imageLayoutVersion":"1.0.0"}""".encodeToByteArray()
        entries["index.json"] = ImageIndex(MediaTypes.OCI_INDEX, listOf(root)).encode()
        blobs.forEach { (digest, bytes) -> entries[ArchiveBuilder.blob(digest)] = bytes }
        return entries
    }

    private fun write(dir: Path, entries: Map<String, ByteArray>): Path =
        ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(entries, Compression.NONE))

    @Test
    fun `a malformed nested image index is a corrupt archive`(@TempDir dir: Path) {
        val bad = "{}".encodeToByteArray()
        val digest = Digest.of(bad)
        val path = write(dir, layout(mapOf(digest to bad), Descriptor(MediaTypes.OCI_INDEX, digest, bad.size.toLong())))

        shouldThrow<CorruptArchiveException> { ImageArchive.open(path).close() }
    }

    @Test
    fun `a malformed config blob is a corrupt archive`(@TempDir dir: Path) {
        val config = """{"architecture":5}""".encodeToByteArray()
        val configDigest = Digest.of(config)
        val manifest =
            ImageManifest(MediaTypes.OCI_MANIFEST, Descriptor(MediaTypes.OCI_CONFIG, configDigest, config.size.toLong()), emptyList())
                .encode()
        val manifestDigest = Digest.of(manifest)
        val path = write(
            dir,
            layout(
                mapOf(configDigest to config, manifestDigest to manifest),
                Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifest.size.toLong()),
            ),
        )

        ImageArchive.open(path).use { archive ->
            shouldThrow<CorruptArchiveException> { archive.metadata() }
        }
    }
}
