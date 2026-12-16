package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.DiffReport
import de.cmdjulian.kirc.cli.DirImageSource
import de.cmdjulian.kirc.cli.DiveLimitExceededException
import de.cmdjulian.kirc.cli.DiveLimits
import de.cmdjulian.kirc.cli.ImageDiff
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.ProgressRenderer
import de.cmdjulian.kirc.cli.TarFileEntry
import de.cmdjulian.kirc.cli.buildFileDiffTree
import de.cmdjulian.kirc.cli.diffHistory
import de.cmdjulian.kirc.cli.diffImageInfo
import de.cmdjulian.kirc.cli.diffLayers
import de.cmdjulian.kirc.cli.diffMetadata
import de.cmdjulian.kirc.cli.finalFilesystem
import de.cmdjulian.kirc.cli.openArchive
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.readLayerTar
import de.cmdjulian.kirc.cli.requireContainerImage
import de.cmdjulian.kirc.cli.resolveImage
import de.cmdjulian.kirc.cli.summarizeFiles
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * What `diff` compares. [needsLayers] types download and read the layers; the others need only the manifest and the
 * config of each image.
 *
 * Extension point: a `packages` type (installed OS and language packages) is added here as `PACKAGES("packages",
 * needsLayers = true)`, with a `packages` section in [DiffReport] computed in [compareImages] from the same layer cache
 * the files diff reads, and a branch in the CLI report, the explorer and the MCP tool.
 */
internal enum class DiffType(val id: String, val needsLayers: Boolean) {
    METADATA("metadata", false),
    LAYERS("layers", false),
    HISTORY("history", false),
    FILES("files", true),
    ;

    companion object {
        /** Every type, what the CLI compares by default. */
        val ALL: Set<DiffType> = entries.toSet()

        /** The types that read no layer, what the MCP tool compares by default. */
        val WITHOUT_LAYERS: Set<DiffType> = entries.filterNot { it.needsLayers }.toSet()

        /** The types [values] name (ids, comma separated values split, `all` for every type); empty for none. */
        fun parse(values: List<String>): Set<DiffType> {
            val ids = values.flatMap { it.split(',') }.map { it.trim().lowercase() }.filter(String::isNotEmpty)
            if ("all" in ids) return ALL
            return ids.mapTo(LinkedHashSet()) { id ->
                entries.firstOrNull { it.id == id }
                    ?: throw InvalidRequestException("unknown diff type '$id', expected one of ${entries.joinToString { it.id }} or all")
            }
        }
    }
}

/**
 * Compares [imageA] with [imageB] (each a registry reference, `oci:`, `dir:`, archive or `docker-daemon:` image) in
 * the [types] asked for. [platform] selects the platform of both (default: the current one, else the first of the
 * index); [parallelism] layers are read at once; [maxEntries] (both images together) and [maxPathLength] guard memory
 * against crafted layers, as for `dive`.
 */
internal data class DiffRequest(
    val imageA: String,
    val imageB: String,
    val platform: String? = null,
    val types: Set<DiffType> = DiffType.ALL,
    val parallelism: Int = DEFAULT_PARALLELISM,
    val maxEntries: Long = DiveLimits.DEFAULT_MAX_ENTRIES,
    val maxPathLength: Int = DiveLimits.DEFAULT_MAX_PATH_LENGTH,
    val access: RegistryAccess = RegistryAccess(),
) {
    /** Checks the options of this request. */
    fun validate() {
        if (types.isEmpty()) throw InvalidRequestException("no diff type selected")
        if (parallelism < 1) throw InvalidRequestException("--parallelism must be at least 1")
        if (maxEntries < 1) throw InvalidRequestException("--max-entries must be at least 1")
        if (maxPathLength < 1) throw InvalidRequestException("--max-path-length must be at least 1")
    }
}

/**
 * One image of a diff, opened: the digest of the platform's manifest, the manifest and config, and the [reader] of its
 * layers.
 */
internal class DiffSide(
    val name: String,
    val manifestDescriptor: Descriptor,
    val manifest: ImageManifest,
    val config: ImageConfig,
    val reader: LayerReader,
)

/** Reads the tar entries of layers. */
internal fun interface LayerReader {
    /** Reads each of [layers] (distinct, none foreign) and hands its entries to [store]. */
    suspend fun read(layers: List<Descriptor>, store: (Digest, List<TarFileEntry>) -> Unit)
}

/** Compares the images of [request]; reading layers (for `files`) reports to [progress]. */
internal suspend fun diffImages(request: DiffRequest, progress: OperationProgress = OperationProgress.None): ImageDiff {
    request.validate()
    val selected = request.platform?.let(::parsePlatform)
    val limits = DiveLimits(request.maxEntries, request.maxPathLength)
    @Suppress("SwallowedException")
    return try {
        DiffSession(request, selected, limits, progress).use { session ->
            val a = session.open(request.imageA)
            val b = session.open(request.imageB)
            compareImages(a, b, request.types)
        }
    } catch (e: DiveLimitExceededException) {
        throw OperationFailedException(e.message ?: "images exceed kirc diff limits")
    }
}

/**
 * Compares [a] with [b] in [types]. Images with the same manifest digest are identical: no layer is read. Otherwise
 * each layer digest is read once, even when both images hold it.
 */
internal suspend fun compareImages(a: DiffSide, b: DiffSide, types: Set<DiffType>): ImageDiff {
    val identical = a.manifestDescriptor.digest == b.manifestDescriptor.digest
    val fileTree = if (DiffType.FILES in types && !identical) {
        val cache = ConcurrentHashMap<Digest, List<TarFileEntry>>()
        for (side in listOf(a, b)) {
            val missing = side.manifest.layers
                .filter { !MediaTypes.isNonDistributable(it.mediaType) && !cache.containsKey(it.digest) }
                .distinctBy { it.digest }
            if (missing.isNotEmpty()) side.reader.read(missing) { digest, entries -> cache[digest] = entries }
        }
        fun filesOf(side: DiffSide) = finalFilesystem(side.manifest.layers.map { cache[it.digest].orEmpty() })
        buildFileDiffTree(filesOf(a), filesOf(b))
    } else {
        null
    }
    val report = DiffReport(
        imageA = diffImageInfo(a.name, a.manifestDescriptor.digest.toString(), a.manifest, a.config, a.manifestDescriptor),
        imageB = diffImageInfo(b.name, b.manifestDescriptor.digest.toString(), b.manifest, b.config, b.manifestDescriptor),
        identical = identical,
        types = DiffType.entries.filter { it in types }.map { it.id },
        metadata = if (DiffType.METADATA in types) diffMetadata(a.config, b.config) else null,
        layers = if (DiffType.LAYERS in types) diffLayers(a.manifest, a.config, b.manifest, b.config) else null,
        history = if (DiffType.HISTORY in types) diffHistory(a.config, b.config) else null,
        files = fileTree?.let { summarizeFiles(it) },
    )
    return ImageDiff(report, fileTree)
}

/** The images of one diff and what they hold open (a registry client, archives, daemon exports) until [close]. */
private class DiffSession(
    private val request: DiffRequest,
    private val selected: Platform?,
    private val limits: DiveLimits,
    private val progress: OperationProgress,
) : AutoCloseable {
    private val resources = ArrayList<AutoCloseable>()
    private var client: SuspendingRegistryClient? = null

    suspend fun open(raw: String): DiffSide = when (val target = parseImageLocation(raw)) {
        is ImageLocation.RegistryRefLoc -> openRegistry(raw, target.reference)

        is ImageLocation.OciDir -> {
            val source = target.selector?.let { ImageSource.ociLayout(target.path, it) } ?: ImageSource.ociLayout(target.path)
            openSource(raw, source, target.reference)
        }

        is ImageLocation.DirLoc -> openSource(raw, DirImageSource(target.path), null)

        is ImageLocation.Archive -> {
            val archive = keep(
                openInterruptibly("kirc-diff-archive-") {
                    openArchive(target.path, { ImageArchive.open(it) }, { ImageArchive.open(it) })
                },
            )
            val image = if (target.tag != null) archive.image(target.tag) else archive.image()
            openSource(raw, image.source(), image.reference)
        }

        is ImageLocation.DockerDaemonLoc -> {
            val source = keep(openInterruptibly("kirc-diff-daemon-") { DockerDaemon.connect().use { it.source(target.reference) } })
            openSource(raw, source, target.reference)
        }
    }

    private fun <T : AutoCloseable> keep(resource: T): T = resource.also(resources::add)

    private suspend fun registryClient(): SuspendingRegistryClient = client ?: run {
        val registries = listOf(request.imageA, request.imageB)
            .mapNotNull { (runCatching { parseImageLocation(it) }.getOrNull() as? ImageLocation.RegistryRefLoc)?.reference?.registry }
            .distinct()
        if (request.access.auth.isExplicit && !request.access.auth.noCreds && registries.size > 1) {
            throw InvalidRequestException(
                "--creds, --username and --password need both images on one registry, got ${registries.joinToString()}",
            )
        }
        keep(createClient(request.access, registries, maxParallel = request.parallelism)).also { client = it }
    }

    private suspend fun openRegistry(name: String, reference: ImageReference): DiffSide {
        val client = registryClient()
        val resolved = resolveRegistryImage(client, reference, selected)
        val manifest = resolved.imageManifest
        requireContainerImage(name, manifest)
        val gate = Semaphore(request.parallelism)
        val reader = LayerReader { layers, store ->
            coroutineScope {
                layers.map { layer ->
                    async {
                        gate.withPermit {
                            val entries = client.blob(reference.repositoryRef, layer.digest) { input ->
                                readLayerTar(input, limits).also { input.transferTo(OutputStream.nullOutputStream()) }
                            }
                            store(layer.digest, entries)
                            progress.message("read layer ${layer.digest.hex.take(SHORT_HEX)} (${ProgressRenderer.formatBytes(layer.size)})")
                        }
                    }
                }.awaitAll()
            }
        }
        return DiffSide(name, resolved.descriptor, manifest, resolved.config.parsed, reader)
    }

    private suspend fun openSource(name: String, source: ImageSource, reference: ImageReference?): DiffSide {
        val (filter, manifestDescriptor) = resolveImage(source, selected)
        val manifest = ImageManifest.parse(runInterruptible(Dispatchers.IO) { source.manifest(manifestDescriptor) })
        requireContainerImage(name, manifest)
        var configBytes: ByteArray? = null
        copyBlobs(source, reference, filter, setOf(manifest.config.digest)) { _, input -> configBytes = input.readBytes() }
        val config =
            ImageConfig.parse(configBytes ?: throw OperationFailedException("the image has no config blob ${manifest.config.digest}"))
        val reader = LayerReader { layers, store ->
            copyBlobs(source, reference, filter, layers.mapTo(HashSet()) { it.digest }) { descriptor, input ->
                store(descriptor.digest, readLayerTar(input, limits))
            }
        }
        return DiffSide(name, manifestDescriptor, manifest, config, reader)
    }

    /** Hands the blobs [wanted] of the image [filter] picks in [source] to [read]: a copy into a sink claiming every other blob. */
    private suspend fun copyBlobs(
        source: ImageSource,
        reference: ImageReference?,
        filter: PlatformFilter,
        wanted: Set<Digest>,
        read: (Descriptor, InputStream) -> Unit,
    ) {
        SuspendingImageOperations.copy(
            source = source,
            sink = CollectingSink(wanted, read),
            reference = reference ?: ImageReference.parse("localhost/diff:latest"),
            platforms = filter,
            parallelism = request.parallelism,
        )
    }

    override fun close() {
        var failure: Throwable? = null
        for (resource in resources.asReversed()) {
            try {
                resource.close()
            } catch (e: Exception) {
                failure?.addSuppressed(e) ?: run { failure = e }
            }
        }
        failure?.let { throw it }
    }
}

/** The platform [selected] of [reference] (none: the current one, else the first image of the index). */
private suspend fun resolveRegistryImage(client: SuspendingRegistryClient, reference: ImageReference, selected: Platform?): ResolvedImage {
    if (selected != null) return client.images().resolve(reference, selected)
    return try {
        client.images().resolve(reference)
    } catch (e: PlatformNotFoundException) {
        val first = e.available.firstOrNull() ?: throw e
        client.images().resolve(reference, first)
    }
}

/** A sink that claims every blob except [wanted] ones it has not seen yet, and hands those to [read]. */
private class CollectingSink(private val wanted: Set<Digest>, private val read: (Descriptor, InputStream) -> Unit) : ImageSink {
    private val seen = ConcurrentHashMap.newKeySet<Digest>()

    override fun contains(descriptor: Descriptor): Boolean = descriptor.digest !in wanted || descriptor.digest in seen

    override fun writeBlob(descriptor: Descriptor, content: InputStream) {
        if (descriptor.digest in wanted && seen.add(descriptor.digest)) read(descriptor, content)
        content.transferTo(OutputStream.nullOutputStream())
    }

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) = Unit

    override fun finish(reference: ImageReference, root: Descriptor) = Unit
}

private const val SHORT_HEX = 12
