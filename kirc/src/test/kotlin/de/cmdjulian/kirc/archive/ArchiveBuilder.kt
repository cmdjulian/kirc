package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.TestImage
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * Builds image archives the way Docker, containerd and skopeo write them, independently of kirc's writer: the entries
 * of each format, then a tar of them in any order, optionally compressed as a whole.
 */
object ArchiveBuilder {
    /** An image of an archive and the name it is saved as (e.g. `app:v1`), `null` for none. */
    class Saved(val image: TestImage, val name: String?)

    /** An OCI image layout: `oci-layout`, `index.json` (annotated like containerd) and the blobs. */
    fun oci(vararg images: Saved): LinkedHashMap<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        entries["oci-layout"] = """{"imageLayoutVersion":"1.0.0"}""".encodeToByteArray()
        val index = images.map { saved ->
            val reference = saved.name?.let { ImageReference.parse(it) }
            val annotations = if (reference ==
                null
            ) {
                emptyMap()
            } else {
                mapOf(Annotations.CONTAINERD_IMAGE_NAME to reference.toString(), Annotations.REF_NAME to reference.tag!!.value)
            }
            saved.image.root.copy(annotations = annotations, platform = null)
        }
        entries["index.json"] = ImageIndex(MediaTypes.OCI_INDEX, index).encode()
        entries["blobs/"] = DIRECTORY
        entries["blobs/sha256/"] = DIRECTORY
        for (saved in images) {
            (saved.image.manifests.mapValues { it.value.bytes } + saved.image.blobs).forEach { [digest, bytes] ->
                entries[blob(digest)] = bytes
            }
        }
        return entries
    }

    /** What `docker save` writes since Docker 25: [oci] plus `manifest.json` and `repositories`. */
    fun docker25(vararg images: Saved): LinkedHashMap<String, ByteArray> {
        val entries = oci(*images)
        val manifestJson = images.flatMap { saved ->
            imageManifests(saved.image).map { (val config, val layers) ->
                val tags = saved.name?.let { listOf(ImageReference.parse(it).familiarString) }.orEmpty()
                ManifestJsonEntry(blob(config.digest), tags.ifEmpty { null }, layers.map { blob(it.digest) })
            }
        }
        entries["manifest.json"] = ArchiveJson.encodeManifest(manifestJson)
        entries["repositories"] = ArchiveJson.encodeRepositories(repositories(*images))
        return entries
    }

    /**
     * What `docker save` wrote before Docker 25: `<config hex>.json`, a directory per layer (named by a v1 id, not a
     * digest) with `VERSION`, `json` and `layer.tar` (uncompressed, or as stored in the [Saved.image] with [compressedLayers]),
     * `manifest.json` and `repositories`. Single-manifest images only.
     */
    fun legacy(vararg images: Saved, compressedLayers: Boolean = false, layerSources: Boolean = false): LinkedHashMap<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        val manifestJson = images.map { saved ->
            (val configDescriptor = config, val manifestLayers = layers) = ImageManifest.parse(saved.image.manifestBytes())
            val config = saved.image.blobs.getValue(configDescriptor.digest)
            entries["${configDescriptor.digest.hex}.json"] = config
            val diffIds = ImageConfig.parse(config).rootfs.diffIds
            val layers = manifestLayers.mapIndexed { i, layer ->
                val id = Digest.of("v1 ${diffIds[i]} ${configDescriptor.digest}".encodeToByteArray()).hex
                val bytes = saved.image.blobs.getValue(layer.digest)
                entries["$id/"] = DIRECTORY
                entries["$id/VERSION"] = "1.0".encodeToByteArray()
                entries["$id/json"] = """{"id":"$id"}""".encodeToByteArray()
                entries["$id/layer.tar"] = if (compressedLayers) bytes else decompress(bytes)
                "$id/layer.tar"
            }
            val sources = if (layerSources) diffIds.zip(manifestLayers).toMap() else null
            val tags = saved.name?.let { listOf(ImageReference.parse(it).familiarString) }
            ManifestJsonEntry("${configDescriptor.digest.hex}.json", tags, layers, sources)
        }
        entries["manifest.json"] = ArchiveJson.encodeManifest(manifestJson)
        entries["repositories"] = ArchiveJson.encodeRepositories(repositories(*images))
        return entries
    }

    /**
     * What `docker save` of the containerd image store writes for an image pulled for some platforms only (containerd's
     * `WithSkipMissing`): [entries] (from [oci] or [docker25]) without the manifests of [missing] (platform images or
     * attestations of the saved index) and the blobs only they use (not those of [kept]), `manifest.json` listing
     * only the images that are there.
     */
    fun partial(
        entries: LinkedHashMap<String, ByteArray>,
        missing: List<TestImage>,
        kept: List<TestImage>,
    ): LinkedHashMap<String, ByteArray> {
        val keep = kept.flatMap { it.blobs.keys + it.manifests.keys }.toSet()
        missing.flatMap { it.blobs.keys + it.manifests.keys }.filter { it !in keep }.forEach { entries.remove(blob(it)) }
        entries["manifest.json"]?.let { bytes ->
            entries["manifest.json"] = ArchiveJson.encodeManifest(ArchiveJson.manifest(bytes, "test").filter { it.config in entries })
        }
        return entries
    }

    /**
     * A zstd frame of one raw block of [content]. With [windowLog] its header has a window descriptor (2^[windowLog]
     * bytes) and a content size field of [sizeBytes] (0, 2, 4 or 8); without, it is a single segment, whose window is
     * the content size [declaredSize] in a field of [sizeBytes] (1, 2, 4 or 8). [dictionaryBytes] (0, 1, 2 or 4) adds
     * a dictionary id.
     */
    fun zstdFrame(
        content: ByteArray,
        windowLog: Int?,
        sizeBytes: Int = 0,
        dictionaryBytes: Int = 0,
        declaredSize: Long = content.size.toLong(),
        checksum: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte()))
        val sizeFlag = when (sizeBytes) {
            0, 1 -> 0
            2 -> 1
            4 -> 2
            else -> 3
        }
        val dictionaryFlag = when (dictionaryBytes) {
            0 -> 0
            1 -> 1
            2 -> 2
            else -> 3
        }
        out.write((sizeFlag shl 6) or (if (windowLog == null) 0x20 else 0) or (if (checksum) 0x04 else 0) or dictionaryFlag)
        if (windowLog != null) out.write((windowLog - 10) shl 3)
        repeat(dictionaryBytes) { out.write(7) }
        val field = if (sizeBytes == 2) declaredSize - 256 else declaredSize
        for (i in 0 until sizeBytes) out.write((field shr (8 * i)).toInt() and 0xff)
        val header = 1 or (content.size shl 3)
        out.write(byteArrayOf(header.toByte(), (header shr 8).toByte(), (header shr 16).toByte()))
        out.write(content)
        if (checksum) out.write(byteArrayOf(0, 0, 0, 0))
        return out.toByteArray()
    }

    /** [bytes] compressed with zstd in a frame after a skippable frame, as `pzstd` and the seekable format write. */
    fun pzstd(bytes: ByteArray): ByteArray = byteArrayOf(0x50, 0x2a, 0x4d, 0x18, 4, 0, 0, 0, 1, 2, 3, 4) + compress(bytes, Compression.ZSTD)

    private fun repositories(vararg images: Saved): Map<String, Map<String, String>> =
        images.filter { it.name != null }.associate { saved ->
            val reference = ImageReference.parse(saved.name!!)
            reference.familiarName to mapOf(reference.tag!!.value to "0".repeat(64))
        }

    /** The image manifests of [image] (the root or the entries of its indexes), without attestations. */
    fun imageManifests(image: TestImage): List<ImageManifest> = image.manifests.values
        .filter { MediaTypes.isImageManifest(it.mediaType) }
        .map { ImageManifest.parse(it.bytes) }
        .filter { manifest -> manifest.layers.none { it.mediaType == MediaTypes.IN_TOTO } }

    fun blob(digest: Digest) = "blobs/${digest.algorithm.value}/${digest.hex}"

    fun decompress(bytes: ByteArray): ByteArray =
        Compression.sniff(bytes).decompress(bytes.inputStream(), Compression.DEFAULT_MAX_ZSTD_WINDOW).readAllBytes()

    /**
     * A tar of [entries] (names ending with `/` are directories), in their order or shuffled with [shuffle], with
     * symbolic [links] (name to target) appended, compressed as a whole with [compression].
     */
    fun tar(
        entries: Map<String, ByteArray>,
        compression: Compression = Compression.NONE,
        shuffle: Random? = null,
        links: Map<String, String> = emptyMap(),
    ): ByteArray {
        val order = entries.entries.toList().let { if (shuffle != null) it.shuffled(shuffle) else it }
        val tar = ByteArrayOutputStream()
        TarArchiveOutputStream(tar).use { out ->
            out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for ([name, bytes] in order) {
                val entry = TarArchiveEntry(name)
                if (bytes !== DIRECTORY) entry.size = bytes.size.toLong()
                out.putArchiveEntry(entry)
                if (bytes !== DIRECTORY) out.write(bytes)
                out.closeArchiveEntry()
            }
            for ([name, target] in links) {
                val entry = TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK)
                entry.linkName = target
                out.putArchiveEntry(entry)
                out.closeArchiveEntry()
            }
        }
        return compress(tar.toByteArray(), compression)
    }

    fun compress(bytes: ByteArray, compression: Compression): ByteArray {
        val out = ByteArrayOutputStream()
        when (compression) {
            Compression.NONE -> return bytes
            Compression.GZIP -> GZIPOutputStream(out).use { it.write(bytes) }
            Compression.ZSTD -> compression.compress(out).use { it.write(bytes) }
        }
        return out.toByteArray()
    }

    /** Writes [bytes] to [name] in [dir]. */
    fun write(dir: Path, name: String, bytes: ByteArray): Path = dir.resolve(name).also { Files.write(it, bytes) }

    /** Marks directory entries. */
    val DIRECTORY = ByteArray(0)
}
