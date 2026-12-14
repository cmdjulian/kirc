package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.BlobProgress
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ExportSettings
import de.cmdjulian.kirc.image.ImageGraph
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.BufferedOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path

/** An image to export: what [reference] points to, restricted to the requested platforms, read by [resolver]. */
internal class ExportImage(val reference: ImageReference, val graph: ImageGraph, val resolver: Resolver)

/** Downloads the blobs of images to export. */
internal fun interface BlobDownloader {
    /** Downloads blob [descriptor] of [image] and hands its verifying stream to [consumer]. */
    fun download(image: ExportImage, descriptor: Descriptor, consumer: (InputStream) -> Unit)
}

/**
 * Writes images as an archive in the [ExportSettings.format]. When [parallelism] is 1, every blob is streamed from
 * the registry straight into the tar in deterministic order (no temporary files). When [parallelism] is greater than 1,
 * the largest blob is streamed directly into the tar while up to `parallelism - 1` further blobs are prefetched
 * concurrently into owner-only temporary spool files (verified before appending, capped by [spoolBudgetBytes]).
 *
 * Metadata and manifests are written first so the archive can be read in one pass; entries have modification time 0 and
 * owner 0:0.
 */
internal class ArchiveWriter(
    private val options: ExportSettings,
    private val parallelism: Int = 1,
    private val spoolDirectory: Path? = null,
    private val spoolBudgetBytes: Long = BlobPrefetcher.DEFAULT_SPOOL_BUDGET_BYTES,
) {
    /** A blob to write: [descriptor], downloaded from the image at [imageIndex] that first referenced it. */
    private data class OwnedBlob(val imageIndex: Int, val descriptor: Descriptor)

    /** A platform image (an image manifest with an image config) of [image]. */
    private class PlatformImage(
        val image: ExportImage,
        val descriptor: Descriptor,
        val manifest: ImageManifest,
        val diffIds: List<Digest>,
        val platform: Platform,
    )

    /**
     * Writes [images] to [output] (not closed); returns the number of blob bytes downloaded for each image.
     *
     * @throws IllegalArgumentException in the LEGACY format if an image has no container image, before anything is written
     */
    fun write(output: OutputStream, images: List<ExportImage>, downloader: BlobDownloader): List<Long> {
        // the archive names the images after their references, unless saved under another name (checked by SavedAs)
        if (options.savedAs == null) images.forEach { it.reference.requireSavableName() }
        // a tar entry and the prefetcher's spool budget need the real size; nothing is written for a broken manifest
        images.flatMap { it.graph.blobs }.firstOrNull { it.size < 0 }?.let {
            throw InvalidManifestException("blob ${it.digest} has a negative size: ${it.size}")
        }
        val platformImages = images.associateWith { platformImages(it) }
        if (options.format == ArchiveFormat.LEGACY) {
            platformImages.entries.firstOrNull { it.value.isEmpty() }?.let { (image, _) ->
                throw IllegalArgumentException(
                    "${image.reference} has no container image (a manifest with an image config), " +
                        "the LEGACY archive format can only hold container images, use DOCKER_25 or OCI",
                )
            }
        }
        val compressed = options.compression.compress(BufferedOutputStream(NonClosing(output), Compression.BUFFER_SIZE))
        try {
            return write(TarArchiveOutputStream(compressed), images, platformImages, downloader)
        } catch (e: Throwable) {
            // the archive is incomplete: nothing more is written, but the compressor's resources are freed
            options.compression.abort(compressed)
            throw e
        }
    }

    private fun write(
        tar: TarArchiveOutputStream,
        images: List<ExportImage>,
        platformImages: Map<ExportImage, List<PlatformImage>>,
        downloader: BlobDownloader,
    ): List<Long> {
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
        val written = HashSet<String>()
        fun file(name: String, bytes: ByteArray) {
            if (written.add(name)) entry(tar, name, bytes.size.toLong()) { it.write(bytes) }
        }

        // metadata
        if (options.format != ArchiveFormat.LEGACY) {
            file("oci-layout", """{"imageLayoutVersion":"1.0.0"}""".encodeToByteArray())
            file("index.json", index(images))
        }
        if (options.format != ArchiveFormat.OCI) {
            file("manifest.json", ArchiveJson.encodeManifest(manifestJson(images, platformImages)))
            file("repositories", ArchiveJson.encodeRepositories(repositories(images, platformImages)))
        }

        // blobs: manifests, configs, layers, each once
        val transferred = LongArray(images.size)
        if (options.format != ArchiveFormat.LEGACY) {
            directory(tar, "blobs/")
            directory(tar, "blobs/sha256/")
            images.forEach { image -> image.graph.manifests.forEach { file(blobPath(it.descriptor.digest), it.bytes) } }
        }
        val blobs = LinkedHashMap<String, OwnedBlob>()
        images.forEachIndexed { i, image ->
            if (options.format == ArchiveFormat.LEGACY) {
                platformImages.getValue(image).forEach { platformImage ->
                    blobs.putIfAbsent(configPath(platformImage.manifest.config.digest), OwnedBlob(i, platformImage.manifest.config))
                    platformImage.manifest.layers.filterNot {
                        MediaTypes.isNonDistributable(it.mediaType)
                    }.forEach { blobs.putIfAbsent(layerPath(it.digest), OwnedBlob(i, it)) }
                }
            } else {
                image.graph.blobs.sortedBy { if (isConfig(it)) 0 else 1 }.forEach {
                    blobs.putIfAbsent(blobPath(it.digest), OwnedBlob(i, it))
                }
            }
        }
        val pendingCount = blobs.count { (path, _) -> path !in written }
        val toDownload = ArrayList<BlobTask>()
        for ((path, owned) in blobs) {
            if (path in written) continue
            val imageIndex = owned.imageIndex
            val descriptor = owned.descriptor
            val image = images[imageIndex]
            written += path
            val cached = image.resolver.cachedConfig(descriptor.digest)
            if (cached != null) {
                val progress = BlobProgress(options.progress, descriptor, pendingCount)
                writeBlobEntry(tar, path, descriptor.size) { out -> out.write(cached.bytes()) }
                progress.finished(ProgressEvent.Kind.COMPLETED)
            } else {
                toDownload += BlobTask(path, imageIndex, descriptor, image)
            }
        }
        val queuedOrder = if (parallelism > 1 && toDownload.size > 1) {
            toDownload.sortedByDescending { it.descriptor.size }
        } else {
            toDownload
        }
        queuedOrder.forEach { BlobProgress(options.progress, it.descriptor, pendingCount).queued() }
        if (parallelism <= 1 || toDownload.size <= 1) {
            for (task in toDownload) {
                val progress = BlobProgress(options.progress, task.descriptor, pendingCount)
                writeBlobEntry(tar, task.path, task.descriptor.size) { out ->
                    downloader.download(task.image, task.descriptor) { input ->
                        progress.track(input).copyTo(out, Compression.BUFFER_SIZE)
                    }
                    transferred[task.imageIndex] += task.descriptor.size
                }
                progress.finished(ProgressEvent.Kind.COMPLETED)
            }
        } else {
            BlobPrefetcher(
                toDownload,
                parallelism,
                options.progress,
                downloader,
                spoolDirectory,
                spoolBudgetBytes,
                pendingCount,
            ).run(transferred) { task, write ->
                writeBlobEntry(tar, task.path, task.descriptor.size, write)
            }
        }
        tar.finish()
        tar.close()
        return transferred.toList()
    }

    // ---------------------------------------------------------------------------------------------------- metadata

    /** The platform images of [image]: its image manifests with image configs, without attestations. */
    private fun platformImages(image: ExportImage): List<PlatformImage> {
        val attestations = image.graph.manifests.flatMap { node ->
            (image.resolver.manifest(node.descriptor).parsed as? ImageIndex)?.manifests.orEmpty()
                .filter { it.isAttestation || (it.platform?.os == "unknown" && it.platform.architecture == "unknown") }
                .map { it.digest }
        }.toSet()
        return image.graph.manifests.mapNotNull { node ->
            if (node.descriptor.digest in attestations) return@mapNotNull null
            val manifest = image.resolver.manifest(node.descriptor).parsed as? ImageManifest ?: return@mapNotNull null
            if (!isConfig(manifest.config)) return@mapNotNull null
            val config = image.resolver.config(manifest.config).parsed
            if (config.os == "unknown" && config.architecture == "unknown") return@mapNotNull null
            PlatformImage(image, node.descriptor, manifest, config.rootfs.diffIds, config.platform)
        }
    }

    /** `index.json`: one entry per reference, named like `docker save` names them. */
    private fun index(images: List<ExportImage>): ByteArray {
        val entries = images.map { image ->
            val saved = options.savedAs
            val fullName = saved?.fullName ?: image.reference.toString()
            val tag = if (saved != null) saved.tag else image.reference.tag
            val annotations = buildMap {
                // the source's own names are stale: the image is named after the reference only
                putAll(image.graph.root.annotations - Annotations.REF_NAME - Annotations.CONTAINERD_IMAGE_NAME)
                put(Annotations.CONTAINERD_IMAGE_NAME, fullName)
                tag?.let { put(Annotations.REF_NAME, it.value) }
            }
            image.graph.root.copy(annotations = annotations)
        }
        // a reference exported twice is listed once
        return ImageIndex(MediaTypes.OCI_INDEX, entries.distinct()).encode()
    }

    /**
     * `manifest.json`: one entry per platform image, the tags of each reference on its image for this machine (the
     * only one unless several platforms are exported), images exported for several references listed once.
     */
    private fun manifestJson(images: List<ExportImage>, platformImages: Map<ExportImage, List<PlatformImage>>): List<ManifestJsonEntry> {
        val tags = LinkedHashMap<Digest, MutableList<String>>()
        val entries = LinkedHashMap<Digest, PlatformImage>()
        for (image in images) {
            val candidates = platformImages.getValue(image)
            candidates.forEach { entries.putIfAbsent(it.descriptor.digest, it) }
            val tagged = main(candidates) ?: continue
            val list = tags.getOrPut(tagged.descriptor.digest) { ArrayList() }
            val tag = if (options.savedAs != null) options.savedAs.repoTag() else repoTag(image.reference)
            tag?.let { if (it !in list) list += it }
        }
        return entries.values.map { platformImage ->
            val config = platformImage.manifest.config
            val layers = platformImage.manifest.layers
            val sources = if (layers.size ==
                platformImage.diffIds.size
            ) {
                platformImage.diffIds.zip(layers).toMap()
            } else {
                null
            }
            ManifestJsonEntry(
                config = if (options.format ==
                    ArchiveFormat.LEGACY
                ) {
                    configPath(config.digest)
                } else {
                    blobPath(config.digest)
                },
                repoTags = tags[platformImage.descriptor.digest]?.takeIf { it.isNotEmpty() },
                layers = layers.map { if (options.format == ArchiveFormat.LEGACY) layerPath(it.digest) else blobPath(it.digest) },
                layerSources =
                sources?.mapValues { (_, layer) -> Descriptor(layer.mediaType, layer.digest, layer.size, urls = layer.urls) },
            )
        }
    }

    /** `repositories`: the top layer of every tagged image by repository and tag. */
    private fun repositories(
        images: List<ExportImage>,
        platformImages: Map<ExportImage, List<PlatformImage>>,
    ): Map<String, Map<String, String>> {
        val result = LinkedHashMap<String, MutableMap<String, String>>()
        for (image in images) {
            val saved = options.savedAs
            val tag = (if (saved != null) saved.tag else image.reference.tag) ?: continue
            val repoName = saved?.familiarName ?: image.reference.familiarName
            val top = main(platformImages.getValue(image))?.manifest?.layers?.lastOrNull() ?: continue
            result.getOrPut(repoName) { LinkedHashMap() }[tag.value] = top.digest.hex
        }
        return result
    }

    /** The platform image tags go to: the only one, else the best for this machine, else the first. */
    private fun main(candidates: List<PlatformImage>): PlatformImage? {
        if (candidates.size <= 1) return candidates.firstOrNull()
        val best = PlatformMatcher.current().select(candidates.map { it.platform })
        return candidates.firstOrNull { it.platform == best } ?: candidates.first()
    }

    private fun repoTag(reference: ImageReference): String? = reference.tag?.let { "${reference.familiarName}:${it.value}" }

    private fun isConfig(descriptor: Descriptor) =
        descriptor.mediaType == MediaTypes.OCI_CONFIG || descriptor.mediaType == MediaTypes.DOCKER_CONFIG

    private fun blobPath(digest: Digest) = "blobs/${digest.algorithm.value}/${digest.hex}"

    private fun configPath(digest: Digest) = "${digest.hex}.json"

    private fun layerPath(digest: Digest) = "${digest.hex}/layer.tar"

    // --------------------------------------------------------------------------------------------------------- tar

    private fun writeBlobEntry(tar: TarArchiveOutputStream, path: String, size: Long, write: (OutputStream) -> Unit) {
        if (options.format == ArchiveFormat.LEGACY && '/' in path) directory(tar, path.substringBeforeLast('/') + "/")
        entry(tar, path, size, write)
    }

    private fun entry(tar: TarArchiveOutputStream, name: String, size: Long, write: (OutputStream) -> Unit) {
        val entry = TarArchiveEntry(name)
        entry.size = size
        entry.mode = FILE_MODE
        normalize(entry)
        tar.putArchiveEntry(entry)
        write(tar)
        tar.closeArchiveEntry()
    }

    private fun directory(tar: TarArchiveOutputStream, name: String) {
        val entry = TarArchiveEntry(name)
        entry.mode = DIRECTORY_MODE
        normalize(entry)
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }

    private fun normalize(entry: TarArchiveEntry) {
        entry.setModTime(0)
        entry.userId = 0
        entry.groupId = 0
        entry.userName = ""
        entry.groupName = ""
    }

    /** Passes everything to [output] but does not close it: the caller owns it. */
    private class NonClosing(output: OutputStream) : FilterOutputStream(output) {
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)

        override fun close() = out.flush()
    }

    private companion object {
        const val FILE_MODE = 0x81a4 // 0100644
        const val DIRECTORY_MODE = 0x41ed // 040755
    }
}
