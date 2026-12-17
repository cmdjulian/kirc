package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.DirImageSource
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.buildInspectOutput
import de.cmdjulian.kirc.cli.resolveImage
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.Platform
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Path

/** Inspects the image of an OCI layout (`oci:`) or of the Docker daemon (`docker-daemon:`), which have no registry API. */
internal suspend fun inspectLocal(target: ImageLocation, request: InspectRequest, selected: Platform?): InspectResult {
    if (request.mode == InspectMode.REFERRERS) throw InvalidRequestException("referrers need a registry image")
    return when (target) {
        is ImageLocation.OciDir -> {
            val source = target.selector?.let { ImageSource.ociLayout(target.path, it) } ?: ImageSource.ociLayout(target.path)
            val blobs = target.path.resolve("blobs")
            inspectSource(target.path.toString(), source, target.reference, request, selected) { layer, offset, length ->
                readFileRange(blobs.resolve(layer.digest.algorithm.toString()).resolve(layer.digest.hex), offset, length)
            }
        }

        is ImageLocation.DockerDaemonLoc -> {
            // the daemon exports the image into a temporary archive, which the source owns and deletes on close
            val source = runInterruptibly { DockerDaemon.connect().use { it.source(target.reference) } }
            // its layers are uncompressed tars, whose size is the blob size: nothing needs to be read
            source.use {
                inspectSource(target.reference.familiarString, it, target.reference, request, selected) { _, _, _ -> ByteArray(0) }
            }
        }

        is ImageLocation.DirLoc -> inspectSource(target.path.toString(), DirImageSource(target.path), null, request, selected) {
                layer,
                offset,
                length,
            ->
            readFileRange(target.path.resolve(layer.digest.hex), offset, length)
        }

        else -> throw InvalidRequestException("inspect supports registry images, archives, oci: and dir: layouts and docker-daemon: images")
    }
}

@Suppress("LongParameterList") // the image, the request and how to read a blob range for the size estimate
private suspend fun inspectSource(
    name: String,
    source: ImageSource,
    reference: ImageReference?,
    request: InspectRequest,
    selected: Platform?,
    readBlob: (layer: Descriptor, offset: Long, length: Int) -> ByteArray,
): InspectResult {
    val root = runInterruptibly { source.root() }
    val (filter, manifestDescriptor) = resolveImage(source, selected)
    val manifestBytes = runInterruptibly { source.manifest(manifestDescriptor) }
    val manifest = ImageManifest.parse(manifestBytes)
    nonImageError(manifest, reference?.repositoryRef?.toString() ?: name, name)?.let { throw OperationFailedException(it) }
    if (request.mode == InspectMode.DIGEST) return InspectResult.DigestOnly(root.digest.toString())
    if (request.mode == InspectMode.RAW) {
        val bytes = if (selected != null ||
            root.digest == manifestDescriptor.digest
        ) {
            manifestBytes
        } else {
            runInterruptibly { source.manifest(root) }
        }
        return InspectResult.RawManifest(bytes.decodeToString())
    }
    val configBytes = readConfig(source, reference, filter, manifest.config.digest)
    if (request.mode == InspectMode.CONFIG) return InspectResult.RawConfig(configBytes.decodeToString())
    val config = ImageConfig.parse(configBytes)
    if (request.mode == InspectMode.SUMMARY) {
        return InspectResult.Summary(buildInspectOutput(name, root.digest, manifest, config, emptyList()))
    }
    val index = if (root.digest != manifestDescriptor.digest) {
        Manifest.parse(runInterruptibly { source.manifest(root) }, root.mediaType) as? ImageIndex
    } else {
        null
    }
    val view = buildViewData(
        repository = reference?.repositoryRef?.toString() ?: name,
        reference = reference?.familiarString ?: name,
        digest = root.digest.toString(),
        selectedManifestDigest = manifestDescriptor.digest.toString(),
        isIndex = index != null,
        mediaType = root.mediaType,
        platformSelection = if (selected != null) "selected via --platform" else "auto-selected",
        manifest = manifest,
        config = config,
        repoTags = emptyList(),
        platforms = index?.manifests.orEmpty().map(::archivePlatformRow),
        annotations = index?.annotations.orEmpty() + manifest.annotations,
        platform = config.platform,
    )
    return InspectResult.View(if (request.uncompressedSize) view.withUncompressedSizes(manifest.layers, readBlob) else view)
}

/** [length] bytes of [file] from [offset] (fewer at its end). */
private fun readFileRange(file: Path, offset: Long, length: Int): ByteArray = RandomAccessFile(file.toFile(), "r").use { raf ->
    raf.seek(offset)
    val bytes = ByteArray(length)
    val read = raf.read(bytes).coerceAtLeast(0)
    bytes.copyOf(read)
}

/**
 * The config blob [configDigest] of [source]: a transfer into a sink that claims every other blob already, so no layer
 * is written anywhere.
 */
private suspend fun readConfig(source: ImageSource, reference: ImageReference?, filter: PlatformFilter, configDigest: Digest): ByteArray {
    val sink = ConfigSink(configDigest)
    SuspendingImageOperations.copy(
        source = source,
        sink = sink,
        reference = reference ?: ImageReference.parse("localhost/inspect:latest"),
        platforms = filter,
        parallelism = 1,
    )
    return sink.config ?: throw OperationFailedException("the image has no config blob $configDigest")
}

private class ConfigSink(private val configDigest: Digest) : ImageSink {
    @Volatile
    var config: ByteArray? = null

    override fun contains(descriptor: Descriptor): Boolean = descriptor.digest != configDigest || config != null

    override fun writeBlob(descriptor: Descriptor, content: InputStream) {
        if (descriptor.digest == configDigest) config = content.readBytes() else content.transferTo(OutputStream.nullOutputStream())
    }

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) = Unit

    override fun finish(reference: ImageReference, root: Descriptor) = Unit
}
