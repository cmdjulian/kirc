package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.cli.DirImageSource
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.decompressLayerStream
import de.cmdjulian.kirc.cli.deleteRecursively
import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.openArchive
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.requireContainerImage
import de.cmdjulian.kirc.cli.resolveImage
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/** The largest config, manifest or attestation blob read into memory. */
internal const val MAX_METADATA_BLOB_BYTES: Int = 64 shl 20

/** A registry image: the client it is read with and the reference the user named. */
internal class RegistryImage(val client: RegistryClient, val reference: ImageReference)

/**
 * One platform's image of a registry, `oci:` layout, archive or `docker-daemon:` location, opened for reading its
 * content: the [manifest], the [config] and the [layers] (base first), each a lazy, decompressed tar stream. Nothing
 * but the manifests and the config is read until a layer is opened, and closing a layer stream early aborts its
 * download, so a walk that stops at the top layer never fetches the base layers.
 *
 * [root] is what the location points to (an index for a multi-platform image), [manifestDescriptor] the selected
 * platform's manifest. [registry] is set for registry images, which can have referrers and cosign signatures. Close it
 * to release the registry client and delete spooled blobs.
 */
@Suppress("LongParameterList") // the resolved image's descriptors, documents and how to read its blobs
internal class OpenedImage(
    /** The location as the user named it, with the `latest` tag it defaulted to ([displayLocation]). */
    val name: String,
    val root: Descriptor,
    val manifestDescriptor: Descriptor,
    val manifest: ImageManifest,
    val config: ImageConfig,
    val registry: RegistryImage?,
    private val content: ImageContent,
    /** The config as stored, for fields [config] does not model (e.g. BuildKit's inline cache). */
    val configBytes: ByteArray = ByteArray(0),
) : AutoCloseable {
    /** The layers, base first; each [LayerSource.open] starts a new decompressed read of the blob. */
    val layers: List<LayerSource> = layers(OperationProgress.None)

    /** Like [layers], each read reported to [progress] as a layer of its running transfer. */
    fun layers(progress: OperationProgress): List<LayerSource> = manifest.layers.map { layer ->
        LayerSource(layer.digest.toString()) {
            decompressLayerStream(reportingRead(content.openBlob(layer), layer, progress))
        }
    }

    /** The image index [root] is, `null` for a single-platform image. */
    val index: ImageIndex? by lazy {
        if (!MediaTypes.isIndex(root.mediaType)) return@lazy null
        runCatching { ImageIndex.parse(content.source.manifest(root)) }.getOrNull()
    }

    /** The platform of the selected image, from its config (with the index entry's variant when the config has none). */
    val platform: String
        get() = listOfNotNull(config.os, config.architecture, config.variant ?: manifestDescriptor.platform?.variant)
            .joinToString("/")

    /** The bytes of manifest [descriptor] of this image's graph (e.g. a BuildKit attestation manifest of the index). */
    fun manifestBytes(descriptor: Descriptor): ByteArray = content.source.manifest(descriptor)

    /** Blob [descriptor] of this image's graph, at most [maxBytes] bytes (more fails with an [IOException]). */
    fun readBlob(descriptor: Descriptor, maxBytes: Int = MAX_METADATA_BLOB_BYTES): ByteArray {
        if (descriptor.size > maxBytes) throw IOException("blob ${descriptor.digest} has ${descriptor.size} bytes, more than $maxBytes")
        val bytes = content.openBlob(descriptor).use { it.readNBytes(maxBytes + 1) }
        if (bytes.size > maxBytes) throw IOException("blob ${descriptor.digest} is larger than $maxBytes bytes")
        return bytes
    }

    override fun close() = content.close()
}

/** Where the manifests and blobs of an opened image come from. */
internal interface ImageContent : AutoCloseable {
    val source: ImageSource

    /** A stream of blob [descriptor] that aborts the read when closed early. */
    fun openBlob(descriptor: Descriptor): InputStream
}

/**
 * Opens the image [image] (a registry reference, `oci:` layout, archive or `docker-daemon:` image) for [platform]
 * (`os/arch[/variant]`; default: this machine's, else the first of the index). Reads the manifests and the config only;
 * [OpenedImage.layers] are opened on demand. Registry images are read with [access].
 */
internal suspend fun openImage(image: String, platform: String?, access: RegistryAccess): OpenedImage {
    val selected = platform?.let(::parsePlatform)
    val content = openContent(image, access)
    try {
        return open(displayLocation(image), content, selected)
    } catch (e: Throwable) {
        content.close()
        throw e
    }
}

/**
 * The manifests and blobs of [image] (a registry reference, `oci:` layout, archive or `docker-daemon:` image); the
 * caller closes it. Registry content is read with [access].
 */
internal suspend fun openContent(image: String, access: RegistryAccess): ImageContent {
    val location = parseImageLocation(image)
    return when (location) {
        is ImageLocation.RegistryRefLoc ->
            RegistryContent(createClient(access, listOf(location.reference.registry)), location.reference, drain = access.cache != null)

        is ImageLocation.OciDir -> OciLayoutContent(location)

        is ImageLocation.Archive -> runInterruptibly { archiveContent(location) }

        is ImageLocation.DockerDaemonLoc -> runInterruptibly { daemonContent(location) }

        is ImageLocation.DirLoc -> DirContent(location)
    }
}

/** The registry image of [content], null for a layout, archive or daemon image. */
internal fun registryImageOf(content: ImageContent): RegistryImage? =
    (content as? RegistryContent)?.let { RegistryImage(it.client.blocking, it.reference) }

private suspend fun open(name: String, content: ImageContent, selected: Platform?): OpenedImage {
    val root = runInterruptibly { content.source.root() }
    val (_, manifestDescriptor) = resolveImage(content.source, selected)
    return runInterruptibly {
        val manifest = ImageManifest.parse(content.source.manifest(manifestDescriptor))
        requireContainerImage(name, manifest)
        val configBytes = content.openBlob(manifest.config).use { it.readNBytes(MAX_METADATA_BLOB_BYTES) }
        val config = ImageConfig.parse(configBytes)
        OpenedImage(name, root, manifestDescriptor, manifest, config, registryImageOf(content), content, configBytes)
    }
}

/**
 * A registry image: manifests on demand, blobs streamed (closing a stream aborts the download) through the client's
 * blob cache, if it has one ([drain]: then a stream closed shortly before its end is read to it, see
 * [RegistryBlobStream]).
 */
private class RegistryContent(val client: SuspendingRegistryClient, val reference: ImageReference, private val drain: Boolean) :
    ImageContent {
    override val source: ImageSource = RegistryImageSource(client.blocking, reference)

    override fun openBlob(descriptor: Descriptor): InputStream =
        openRegistryBlob(client.blocking, reference.repositoryRef, descriptor, drain)

    override fun close() = client.close()
}

/** An OCI layout: the blob files are read directly. */
private class OciLayoutContent(location: ImageLocation.OciDir) : ImageContent {
    private val blobs: Path = location.path.resolve("blobs")
    override val source: ImageSource = location.selector?.let { ImageSource.ociLayout(location.path, it) }
        ?: ImageSource.ociLayout(location.path)

    override fun openBlob(descriptor: Descriptor): InputStream {
        val file = blobs.resolve(descriptor.digest.algorithm.value).resolve(descriptor.digest.hex)
        if (!Files.isRegularFile(file)) throw IOException("blob ${descriptor.digest} is missing from the OCI layout")
        return Files.newInputStream(file)
    }

    override fun close() = Unit
}

/** A `dir:` image (skopeo's dir transport): the blob files are named by their hex digest next to `manifest.json`. */
private class DirContent(location: ImageLocation.DirLoc) : ImageContent {
    private val directory: Path = location.path
    override val source: ImageSource = DirImageSource(directory)

    override fun openBlob(descriptor: Descriptor): InputStream {
        val file = directory.resolve(descriptor.digest.hex)
        if (!Files.isRegularFile(file)) throw IOException("blob ${descriptor.digest} is missing from the dir: image $directory")
        return Files.newInputStream(file)
    }

    override fun close() = Unit
}

private fun archiveContent(location: ImageLocation.Archive): ImageContent {
    val archive = openArchive(location.path, { ImageArchive.open(it) }, { ImageArchive.open(it) })
    return try {
        val image = if (location.tag != null) archive.image(location.tag) else archive.image()
        SpooledContent(image.source(), archive)
    } catch (e: Throwable) {
        archive.close()
        throw e
    }
}

private fun daemonContent(location: ImageLocation.DockerDaemonLoc): ImageContent {
    // the daemon exports the image into a temporary archive, which the source owns and deletes on close
    val source = DockerDaemon.connect().use { it.source(location.reference) }
    return SpooledContent(source, source)
}

/**
 * An image source without direct blob access (an archive, the Docker daemon's export): each blob is copied once, when
 * first opened, into a temporary file by a transfer into a sink that claims every other blob already, so no other
 * blob is read. [owner] is closed with it.
 */
private class SpooledContent(override val source: ImageSource, private val owner: AutoCloseable) : ImageContent {
    private val spooled = ConcurrentHashMap<Digest, Path>()
    private var dir: Path? = null

    @Synchronized
    private fun spoolDirectory(): Path = dir ?: Files.createTempDirectory("kirc-image-").also { dir = it }

    override fun openBlob(descriptor: Descriptor): InputStream {
        val file = spooled.getOrPut(descriptor.digest) { spool(descriptor.digest) }
        return Files.newInputStream(file)
    }

    private fun spool(digest: Digest): Path {
        val target = spoolDirectory().resolve(digest.hex)
        val sink = SingleBlobSink(digest, target)
        ImageOperations.copy(source, sink, ImageReference.parse("localhost/kirc-read:latest"), PlatformFilter.all())
        if (!sink.written) throw IOException("blob $digest is not part of the image")
        return target
    }

    override fun close() {
        try {
            owner.close()
        } finally {
            dir?.let { val _ = runCatching { deleteRecursively(it) } }
        }
    }
}

/** Claims every blob but [digest], which it writes to [target]. */
private class SingleBlobSink(private val digest: Digest, private val target: Path) : ImageSink {
    @Volatile
    var written: Boolean = false

    override fun contains(descriptor: Descriptor): Boolean = descriptor.digest != digest || written

    override fun writeBlob(descriptor: Descriptor, content: InputStream) {
        val part = target.resolveSibling(target.fileName.toString() + ".part")
        Files.copy(content, part, StandardCopyOption.REPLACE_EXISTING)
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
        written = true
    }

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) = Unit

    override fun finish(reference: ImageReference, root: Descriptor) = Unit
}
