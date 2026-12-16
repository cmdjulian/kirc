package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.buildInspectOutput
import de.cmdjulian.kirc.cli.resolveImage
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.InputStream
import java.io.OutputStream

/** Inspects the image of an OCI layout (`oci:`) or of the Docker daemon (`docker-daemon:`), which have no registry API. */
internal suspend fun inspectLocal(target: ImageLocation, request: InspectRequest, selected: Platform?): InspectResult {
    if (request.mode == InspectMode.REFERRERS) throw InvalidRequestException("referrers need a registry image")
    return when (target) {
        is ImageLocation.OciDir -> {
            val source = target.selector?.let { ImageSource.ociLayout(target.path, it) } ?: ImageSource.ociLayout(target.path)
            inspectSource(target.path.toString(), source, target.reference, request, selected)
        }

        is ImageLocation.DockerDaemonLoc -> {
            // the daemon exports the image into a temporary archive, which the source owns and deletes on close
            val source = runInterruptible(Dispatchers.IO) { DockerDaemon.connect().use { it.source(target.reference) } }
            source.use { inspectSource(target.reference.familiarString, it, target.reference, request, selected) }
        }

        else -> throw InvalidRequestException("inspect supports registry images, archives, oci: layouts and docker-daemon: images")
    }
}

private suspend fun inspectSource(
    name: String,
    source: ImageSource,
    reference: ImageReference?,
    request: InspectRequest,
    selected: Platform?,
): InspectResult {
    val root = runInterruptible(Dispatchers.IO) { source.root() }
    val (filter, manifestDescriptor) = resolveImage(source, selected)
    if (request.mode == InspectMode.DIGEST) return InspectResult.DigestOnly(root.digest.toString())
    if (request.mode == InspectMode.RAW) {
        val descriptor = if (selected != null) manifestDescriptor else root
        return InspectResult.RawManifest(runInterruptible(Dispatchers.IO) { source.manifest(descriptor) }.decodeToString())
    }
    val manifest = ImageManifest.parse(runInterruptible(Dispatchers.IO) { source.manifest(manifestDescriptor) })
    val configBytes = readConfig(source, reference, filter, manifest.config.digest)
    if (request.mode == InspectMode.CONFIG) return InspectResult.RawConfig(configBytes.decodeToString())
    val config = ImageConfig.parse(configBytes)
    if (request.mode == InspectMode.SUMMARY) {
        return InspectResult.Summary(buildInspectOutput(name, root.digest, manifest, config, emptyList()))
    }
    val index = if (root.digest != manifestDescriptor.digest) {
        Manifest.parse(runInterruptible(Dispatchers.IO) { source.manifest(root) }, root.mediaType) as? ImageIndex
    } else {
        null
    }
    return InspectResult.View(
        buildViewData(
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
        ),
    )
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
