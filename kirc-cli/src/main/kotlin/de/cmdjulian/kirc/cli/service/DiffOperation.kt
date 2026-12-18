package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.DiffReport
import de.cmdjulian.kirc.cli.DirImageSource
import de.cmdjulian.kirc.cli.DiveLimitExceededException
import de.cmdjulian.kirc.cli.DiveLimits
import de.cmdjulian.kirc.cli.FileChange
import de.cmdjulian.kirc.cli.FileDiff
import de.cmdjulian.kirc.cli.FileVersion
import de.cmdjulian.kirc.cli.ImageDiff
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.SizeDiff
import de.cmdjulian.kirc.cli.TarFileEntry
import de.cmdjulian.kirc.cli.buildFileDiffTree
import de.cmdjulian.kirc.cli.decompressLayerStream
import de.cmdjulian.kirc.cli.deleteRecursively
import de.cmdjulian.kirc.cli.diffHistory
import de.cmdjulian.kirc.cli.diffImageInfo
import de.cmdjulian.kirc.cli.diffLayers
import de.cmdjulian.kirc.cli.diffMetadata
import de.cmdjulian.kirc.cli.diffPackages
import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.finalFilesystem
import de.cmdjulian.kirc.cli.openArchive
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.readLayerTar
import de.cmdjulian.kirc.cli.requireContainerImage
import de.cmdjulian.kirc.cli.resolveImage
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.summarizeFiles
import de.cmdjulian.kirc.cli.supplychain.imagefs.DEFAULT_MAX_READ_BYTES
import de.cmdjulian.kirc.cli.supplychain.imagefs.EntryKind
import de.cmdjulian.kirc.cli.supplychain.imagefs.ImageFsLimitException
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import de.cmdjulian.kirc.cli.supplychain.imagefs.ReadFileResult
import de.cmdjulian.kirc.cli.supplychain.imagefs.readFile
import de.cmdjulian.kirc.cli.supplychain.imagefs.scanLayer
import de.cmdjulian.kirc.cli.supplychain.sbom.generateSbom
import de.cmdjulian.kirc.cli.unifiedDiff
import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.ImageOperations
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
import de.cmdjulian.kirc.model.RepositoryRef
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * What `diff` compares, in report order. [needsLayers] types read whole layers; `size` counts the uncompressed bytes of
 * those reads, without them it reads a few bytes of each layer blob; the others read only manifest and config.
 */
internal enum class DiffType(val id: String, val needsLayers: Boolean) {
    SIZE("size", false),
    METADATA("metadata", false),
    HISTORY("history", false),
    LAYERS("layers", false),
    PACKAGES("packages", true),
    FILES("files", true),
    ;

    companion object {
        /** Every type (`all`). */
        val ALL: Set<DiffType> = entries.toSet()

        /** What the CLI compares by default: sizes, config and packages. */
        val DEFAULT: Set<DiffType> = setOf(SIZE, METADATA, PACKAGES)

        /** The types that read no whole layer, what the MCP tool compares by default. */
        val WITHOUT_LAYERS: Set<DiffType> = entries.filterNot { it.needsLayers }.toSet()
    }
}

/** What one `diff` compares: the [types] and the [files] (absolute paths) to diff line by line. */
internal data class DiffSelection(val types: Set<DiffType>, val files: List<String>) {
    /** Whether nothing was selected. */
    fun isEmpty(): Boolean = types.isEmpty() && files.isEmpty()

    companion object {
        private const val FILE_PREFIX = "file="

        /**
         * The selection [values] name, one per value: a type id, `all` for every type, or `file=PATH` for the unified
         * diff of the file `PATH` (repeatable). Empty for none.
         */
        fun parse(values: List<String>): DiffSelection {
            val types = LinkedHashSet<DiffType>()
            val files = ArrayList<String>()
            for (raw in values) {
                val value = raw.trim()
                if (value.startsWith(FILE_PREFIX, ignoreCase = true)) {
                    val path = value.substring(FILE_PREFIX.length).trim()
                    if (path.isEmpty()) throw InvalidRequestException("file= needs a path, e.g. file=/etc/passwd")
                    if (path !in files) files += path
                    continue
                }
                val id = value.lowercase()
                if (id == "all") {
                    types += DiffType.ALL
                    continue
                }
                types += DiffType.entries.firstOrNull { it.id == id }
                    ?: throw InvalidRequestException(
                        "unknown diff type '$value', expected one of ${DiffType.entries.joinToString { it.id }}, all or file=PATH",
                    )
            }
            return DiffSelection(types, files)
        }
    }
}

/**
 * Compares [imageA] with [imageB] (each a registry reference, `oci:`, `dir:`, archive or `docker-daemon:` image) in
 * the [types] asked for, plus a unified diff of each of [files] (absolute paths in the images). [platform] selects the
 * platform of both (default: the current one, else the first of the index); [parallelism] layers are read at once;
 * [maxEntries] (both images together) and [maxPathLength] guard memory against crafted layers, as for `dive`.
 */
internal data class DiffRequest(
    val imageA: String,
    val imageB: String,
    val platform: String? = null,
    val types: Set<DiffType> = DiffType.DEFAULT,
    val files: List<String> = emptyList(),
    val parallelism: Int = DEFAULT_PARALLELISM,
    val maxEntries: Long = DiveLimits.DEFAULT_MAX_ENTRIES,
    val maxPathLength: Int = DiveLimits.DEFAULT_MAX_PATH_LENGTH,
    val access: RegistryAccess = RegistryAccess(),
) {
    /** Checks the options of this request. */
    fun validate() {
        if (files.isEmpty() && types.isEmpty()) throw InvalidRequestException("no diff type selected")
        if (files.any { it.isBlank() }) throw InvalidRequestException("the file to compare is empty")
        if (parallelism < 1) throw InvalidRequestException("--parallelism must be at least 1")
        if (maxEntries < 1) throw InvalidRequestException("--max-entries must be at least 1")
        if (maxPathLength < 1) throw InvalidRequestException("--max-path-length must be at least 1")
    }
}

/** One image of a diff, opened: the digest of the platform's manifest, the manifest and config, and its layer [blobs]. */
internal class DiffSide(
    val name: String,
    val manifestDescriptor: Descriptor,
    val manifest: ImageManifest,
    val config: ImageConfig,
    val blobs: LayerBlobs,
)

/** The layer blobs of an image (compressed, as in the manifest). */
internal interface LayerBlobs {
    /** A stream of the whole blob of [layer]; closing it early aborts a download. */
    fun open(layer: Descriptor): InputStream

    /** [length] bytes of the blob of [layer] from [offset] (fewer at its end). */
    fun range(layer: Descriptor, offset: Long, length: Int): ByteArray
}

/** How a diff reads layers: [limits] guard the file lists, [parallelism] layers at once, reads reported to [progress]. */
internal class DiffOptions(
    val limits: DiveLimits = DiveLimits(),
    val parallelism: Int = DEFAULT_PARALLELISM,
    val progress: OperationProgress = OperationProgress.None,
)

/** Compares the images of [request]; reading layers reports to [progress]. */
internal suspend fun diffImages(request: DiffRequest, progress: OperationProgress = OperationProgress.None): ImageDiff {
    request.validate()
    val selected = request.platform?.let(::parsePlatform)
    val options = DiffOptions(DiveLimits(request.maxEntries, request.maxPathLength), request.parallelism, progress)
    @Suppress("SwallowedException")
    return try {
        DiffSession(request, selected).use { session ->
            progress.step("Resolving ${request.imageA}")
            val a = session.open(request.imageA)
            progress.step("Resolving ${request.imageB}")
            val b = session.open(request.imageB)
            compareImages(a, b, request.types, options, request.files)
        }
    } catch (e: DiveLimitExceededException) {
        throw OperationFailedException(e.message ?: "images exceed kirc diff limits")
    } catch (e: ImageFsLimitException) {
        throw OperationFailedException(e.message ?: "images exceed kirc diff limits")
    }
}

/**
 * Compares [a] with [b] in [types]. Images with the same manifest digest are identical: no layer is read. Otherwise
 * the files diff reads each layer digest once, even when both images hold it, and the packages are detected from each
 * image's layers (a second, streamed read of the layers when files are compared too). Each of [paths] gets a unified
 * diff, see [compareFile].
 */
internal suspend fun compareImages(
    a: DiffSide,
    b: DiffSide,
    types: Set<DiffType>,
    options: DiffOptions = DiffOptions(),
    paths: List<String> = emptyList(),
): ImageDiff = coroutineScope {
    val identical = a.manifestDescriptor.digest == b.manifestDescriptor.digest
    val sizes = LayerTarSizes()
    // the files first: registry blobs they download are kept for the packages (see DiffSession)
    val fileTree = if (DiffType.FILES in types && !identical) readFileTree(a, b, options, sizes) else null
    val packages = if (DiffType.PACKAGES in types && !identical) {
        options.progress.transfer("Detecting packages in")
        val documents = listOf(a, b).map { async { packagesOf(it, options, sizes) } }.awaitAll()
        diffPackages(documents[0], documents[1])
    } else {
        null
    }
    val files = fileTree?.let { summarizeFiles(it) }
    options.progress.step("Comparing the images")
    val report = DiffReport(
        imageA = diffImageInfo(a.name, a.manifestDescriptor.digest.toString(), a.manifest, a.config, a.manifestDescriptor),
        imageB = diffImageInfo(b.name, b.manifestDescriptor.digest.toString(), b.manifest, b.config, b.manifestDescriptor),
        identical = identical,
        types = DiffType.entries.filter { it in types }.map { it.id },
        size = if (DiffType.SIZE in types) sizeDiff(a, b, sizes, identical) else null,
        metadata = if (DiffType.METADATA in types) diffMetadata(a.config, b.config) else null,
        history = if (DiffType.HISTORY in types) diffHistory(a.config, b.config) else null,
        layers = if (DiffType.LAYERS in types) diffLayers(a.manifest, a.config, b.manifest, b.config) else null,
        packages = packages,
        files = files,
        fileDiffs = if (paths.isEmpty() || identical) null else paths.map { compareFile(a, b, it) },
    )
    ImageDiff(report, fileTree)
}

/** Reads the layers of [a] and [b] (each digest once, [DiffOptions.parallelism] at once) and merges their final filesystems. */
private suspend fun readFileTree(a: DiffSide, b: DiffSide, options: DiffOptions, sizes: LayerTarSizes) = coroutineScope {
    val cache = ConcurrentHashMap<Digest, List<TarFileEntry>>()
    val owners = LinkedHashMap<Digest, Pair<DiffSide, Descriptor>>()
    for (side in listOf(a, b)) {
        for (layer in side.manifest.layers) {
            if (!MediaTypes.isNonDistributable(layer.mediaType)) owners.putIfAbsent(layer.digest, side to layer)
        }
    }
    val gate = Semaphore(options.parallelism)
    options.progress.transfer("Reading")
    owners.map { (digest, owner) ->
        async {
            gate.withPermit {
                val (side, layer) = owner
                cache[digest] = runInterruptibly {
                    reportingRead(side.blobs.open(layer), layer, options.progress, owners.size).use { input ->
                        // counted decompressed; readLayerTar finds a plain tar then
                        val tar = sizes.counting(layer.digest, decompressLayerStream(Unclosable(input)))
                        tar.use { readLayerTar(it, options.limits, hashContent = true) }
                            .also { input.transferTo(OutputStream.nullOutputStream()) }
                    }
                }
            }
        }
    }.awaitAll()
    fun filesOf(side: DiffSide) = finalFilesystem(side.manifest.layers.map { cache[it.digest].orEmpty() })
    buildFileDiffTree(filesOf(a), filesOf(b))
}

/** The packages detected in the layers of [side]; the uncompressed size of each layer read to its end goes to [sizes]. */
private suspend fun packagesOf(side: DiffSide, options: DiffOptions, sizes: LayerTarSizes) =
    runInterruptibly { generateSbom(layerSources(side, sizes, options.progress), side.name) }

/**
 * The layers of [side] as decompressed tar streams; a foreign layer, which cannot be fetched, as an empty tar. With
 * [sizes], the uncompressed bytes of each layer read to its end are counted into it; the reads are reported to [progress].
 */
private fun layerSources(
    side: DiffSide,
    sizes: LayerTarSizes? = null,
    progress: OperationProgress = OperationProgress.None,
): List<LayerSource> = side.manifest.layers.map { layer ->
    LayerSource(layer.digest.toString()) {
        if (MediaTypes.isNonDistributable(layer.mediaType)) {
            ByteArrayInputStream(ByteArray(EMPTY_TAR_BYTES))
        } else {
            val tar = decompressLayerStream(reportingRead(side.blobs.open(layer), layer, progress))
            sizes?.counting(layer.digest, tar) ?: tar
        }
    }
}

/**
 * The sizes of [a] and [b]: compressed from the manifests, uncompressed the sum of the layer tars (see [SizeDiff]). A
 * layer read to its end by this diff counts with its exact size from [sizes], any other is estimated from a few bytes
 * of its blob ([estimateUncompressedSize]); one whose size cannot be told is left out and counted as unknown.
 */
private suspend fun sizeDiff(a: DiffSide, b: DiffSide, sizes: LayerTarSizes, identical: Boolean): SizeDiff {
    val uncompressedA = uncompressedSize(a, sizes)
    val uncompressedB = if (identical) uncompressedA else uncompressedSize(b, sizes)
    return SizeDiff(
        compressedA = compressedSize(a.manifest),
        compressedB = compressedSize(b.manifest),
        uncompressedA = uncompressedA.bytes,
        uncompressedB = uncompressedB.bytes,
        uncompressedExact = uncompressedA.exact && uncompressedB.exact,
        unknownLayersA = uncompressedA.unknown,
        unknownLayersB = uncompressedB.unknown,
        unknownReason = (uncompressedA.reasons + uncompressedB.reasons).distinct().takeIf { it.isNotEmpty() }?.joinToString("; "),
    )
}

private fun compressedSize(manifest: ImageManifest): Long =
    manifest.layers.filter { !MediaTypes.isNonDistributable(it.mediaType) }.sumOf { it.size }

/**
 * The uncompressed size of an image's layers: the sum of those whose size is known ([bytes], `null` if none is),
 * whether every one was counted exactly, how many are [unknown] and why.
 */
private class UncompressedSize(val bytes: Long?, val exact: Boolean, val unknown: Int, val reasons: List<String>)

/** One layer's uncompressed size: [bytes] and whether it was counted exactly, or why it is unknown ([reason]). */
private class LayerSize(val bytes: Long?, val exact: Boolean = false, val reason: String? = null)

/** The uncompressed size of [side]'s layers: counted ones from [sizes], the others estimated, at most [SIZE_PARALLELISM] at once. */
private suspend fun uncompressedSize(side: DiffSide, sizes: LayerTarSizes): UncompressedSize = coroutineScope {
    val gate = Semaphore(SIZE_PARALLELISM)
    val layers = side.manifest.layers.filter { !MediaTypes.isNonDistributable(it.mediaType) }
    val results = layers.map { layer ->
        async {
            sizes[layer.digest]?.let { return@async LayerSize(it, exact = true) }
            gate.withPermit { runInterruptibly { estimatedLayerSize(side.blobs, layer) } }
        }
    }.awaitAll()
    val known = results.mapNotNull { it.bytes }
    UncompressedSize(
        bytes = if (known.isEmpty() && results.isNotEmpty()) null else known.sum(),
        exact = results.all { it.exact },
        unknown = results.count { it.bytes == null },
        reasons = results.mapNotNull { it.reason },
    )
}

/** The estimated uncompressed size of [layer]; a failed range request is tried once more. */
private fun estimatedLayerSize(blobs: LayerBlobs, layer: Descriptor): LayerSize {
    var attempt = 0
    while (true) {
        try {
            val size = estimateUncompressedSize(
                layer,
                tail = { length -> blobs.range(layer, (layer.size - length).coerceAtLeast(0), length) },
                head = { length -> blobs.range(layer, 0, minOf(length.toLong(), layer.size).toInt()) },
            )
            return LayerSize(size, reason = if (size == null) NO_SIZE_HEADER else null)
        } catch (_: IOException) {
            if (++attempt >= RANGE_ATTEMPTS) return LayerSize(null, reason = RANGE_FAILED)
        }
    }
}

/**
 * The exact uncompressed sizes of the layers this diff read to their end, by digest. [counting] wraps a decompressed
 * layer stream: when it is closed at its end, or within [DRAIN_LIMIT] bytes of it (the tar readers stop at the
 * end-of-archive marker, before the padding), the bytes it held are recorded.
 */
internal class LayerTarSizes {
    private val sizes = ConcurrentHashMap<Digest, Long>()

    /** The uncompressed size of the layer [digest], `null` if no read of it got to its end. */
    operator fun get(digest: Digest): Long? = sizes[digest]

    /** [tar] (the decompressed layer [digest]), counting its bytes. */
    fun counting(digest: Digest, tar: InputStream): InputStream = CountingStream(tar) { sizes.putIfAbsent(digest, it) }

    private class CountingStream(input: InputStream, private val complete: (Long) -> Unit) : FilterInputStream(input) {
        private var count = 0L
        private var ended = false
        private var closed = false

        override fun read(): Int = super.read().also { if (it < 0) ended = true else count++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it < 0) ended = true else count += it }

        override fun skip(n: Long): Long {
            val buffer = ByteArray(minOf(n, HASH_BUFFER.toLong()).toInt().coerceAtLeast(1))
            val read = read(buffer, 0, buffer.size)
            return if (read < 0) 0 else read.toLong()
        }

        override fun markSupported(): Boolean = false

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (!ended) drain()
                if (ended) complete(count)
            } finally {
                super.close()
            }
        }

        /** Reads on to the end if that is at most [DRAIN_LIMIT] bytes away. */
        @Suppress("SwallowedException")
        private fun drain() {
            val buffer = ByteArray(DRAIN_BUFFER)
            var left = DRAIN_LIMIT
            try {
                while (!ended && left > 0) {
                    val read = read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read > 0) left -= read
                }
            } catch (_: IOException) {
                ended = false
            }
        }
    }

    private companion object {
        const val DRAIN_LIMIT = 1L shl 20
        const val DRAIN_BUFFER = 8 * 1024
    }
}

/** [input] that is not closed by the reader it is handed to. */
private class Unclosable(input: InputStream) : FilterInputStream(input) {
    override fun close() = Unit
}

/**
 * Compares the file [path] of [a] and [b] (the final filesystems, symlinks followed): read top-down, so only the
 * layers down to the one holding the file are opened. Text files up to [DEFAULT_MAX_READ_BYTES] get a unified diff;
 * binary or larger files are compared by size and SHA-256. Fails when neither image has the file.
 */
internal suspend fun compareFile(a: DiffSide, b: DiffSide, path: String): FileDiff = coroutineScope {
    val readA = async { runInterruptibly { readFile(layerSources(a), path, DEFAULT_MAX_READ_BYTES) } }
    val readB = async { runInterruptibly { readFile(layerSources(b), path, DEFAULT_MAX_READ_BYTES) } }
    fileDiff(a, b, readA.await(), readB.await())
}

private suspend fun fileDiff(a: DiffSide, b: DiffSide, resultA: ReadFileResult, resultB: ReadFileResult): FileDiff {
    val foundA = resultA as? ReadFileResult.Found
    val foundB = resultB as? ReadFileResult.Found
    if (foundA == null && foundB == null) {
        throw OperationFailedException(
            "${resultA.path} is no file in either image (A: ${missingReason(resultA)}; B: ${missingReason(resultB)})",
        )
    }
    val versionA = foundA?.let { version(a, it) }
    val versionB = foundB?.let { version(b, it) }
    val tooLarge = foundA?.truncated == true || foundB?.truncated == true
    val binary = !tooLarge && (foundA?.isText == false || foundB?.isText == false)
    val same = versionA != null && versionB != null && versionA.size == versionB.size && versionA.sha256 == versionB.sha256
    return FileDiff(
        path = resultA.path,
        change = when {
            foundA == null -> FileChange.ADDED
            foundB == null -> FileChange.REMOVED
            same -> FileChange.UNCHANGED
            else -> FileChange.MODIFIED
        },
        a = versionA,
        b = versionB,
        missingA = if (foundA == null) missingReason(resultA) else null,
        missingB = if (foundB == null) missingReason(resultB) else null,
        binary = binary,
        tooLarge = tooLarge,
        diff = if (tooLarge || binary ||
            same
        ) {
            null
        } else {
            unifiedDiff(foundA?.bytes?.decodeToString().orEmpty(), foundB?.bytes?.decodeToString().orEmpty())
        },
    )
}

private fun missingReason(result: ReadFileResult): String = when (result) {
    is ReadFileResult.NotFound -> result.reason
    is ReadFileResult.IsDirectory -> "a directory"
    else -> "not a file"
}

/** The version of the file [found] in [side]; the SHA-256 of a file larger than what was read is streamed from its layer. */
private suspend fun version(side: DiffSide, found: ReadFileResult.Found): FileVersion {
    val sha256 = if (!found.truncated) {
        sha256Hex(ByteArrayInputStream(found.bytes))
    } else {
        runInterruptibly { hashLayerFile(layerSources(side)[found.layerIndex], found.resolvedPath.removePrefix("/")) }
    }
    return FileVersion(
        size = found.size,
        sha256 = sha256,
        layer = found.layerIndex + 1,
        resolvedPath = found.resolvedPath.takeIf { it != found.path },
    )
}

/** The SHA-256 of the regular file [path] of [layer], `null` if it is no regular file there (a hard link). */
private fun hashLayerFile(layer: LayerSource, path: String): String? {
    var digest: String? = null
    scanLayer(layer) { entry, content ->
        if (entry.path == path && entry.kind == EntryKind.FILE) {
            digest = sha256Hex(content)
            false
        } else {
            true
        }
    }
    return digest
}

private fun sha256Hex(input: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(HASH_BUFFER)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    return HexFormat.of().formatHex(digest.digest())
}

/**
 * The images of one diff and what they hold open (a registry client, archives, daemon exports, spooled blobs) until
 * [close]. When both the files and the packages of registry images are compared, their layer blobs are kept in a
 * temporary directory during the first read, so the second one reads from disk instead of downloading them again.
 */
private class DiffSession(private val request: DiffRequest, private val selected: Platform?) : AutoCloseable {
    private val resources = ArrayList<AutoCloseable>()
    private var client: SuspendingRegistryClient? = null
    private var spoolDir: Path? = null
    private val kept = ConcurrentHashMap<Digest, Path>()

    /** The layers whose first read was left to the blob cache, see [KeepingBlobs]. */
    private val leftToCache: MutableSet<Digest> = ConcurrentHashMap.newKeySet()
    private val keepDownloads = DiffType.FILES in request.types && DiffType.PACKAGES in request.types

    suspend fun open(raw: String): DiffSide = when (val target = parseImageLocation(raw)) {
        is ImageLocation.RegistryRefLoc -> openRegistry(raw, target.reference)

        is ImageLocation.OciDir -> {
            val source = target.selector?.let { ImageSource.ociLayout(target.path, it) } ?: ImageSource.ociLayout(target.path)
            val blobs = target.path.resolve("blobs")
            openSource(raw, source, target.reference) { _, _ ->
                FileBlobs { blobs.resolve(it.digest.algorithm.value).resolve(it.digest.hex) }
            }
        }

        is ImageLocation.DirLoc -> openSource(raw, DirImageSource(target.path), null) { _, _ ->
            FileBlobs { target.path.resolve(it.digest.hex) }
        }

        is ImageLocation.Archive -> {
            val archive = keep(
                openInterruptibly("kirc-diff-archive-") {
                    openArchive(target.path, { ImageArchive.open(it) }, { ImageArchive.open(it) })
                },
            )
            val image = if (target.tag != null) archive.image(target.tag) else archive.image()
            val source = image.source()
            openSource(raw, source, image.reference) { filter, manifest -> SpooledBlobs { spool(source, filter, manifest) } }
        }

        is ImageLocation.DockerDaemonLoc -> {
            val source = keep(openInterruptibly("kirc-diff-daemon-") { DockerDaemon.connect().use { it.source(target.reference) } })
            openSource(raw, source, target.reference) { filter, manifest -> SpooledBlobs { spool(source, filter, manifest) } }
        }
    }

    private fun <T : AutoCloseable> keep(resource: T): T = resource.also(resources::add)

    @Synchronized
    private fun spoolDirectory(): Path = spoolDir ?: Files.createTempDirectory("kirc-diff-").also { spoolDir = it }

    private fun registryClient(): SuspendingRegistryClient = client ?: run {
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
        val registryBlobs = RegistryBlobs(client.blocking, reference.repositoryRef, drain = request.access.cache != null)
        val blobs = if (keepDownloads) {
            KeepingBlobs(registryBlobs, kept, ::spoolDirectory, request.access.cache, leftToCache)
        } else {
            registryBlobs
        }
        return DiffSide(displayLocation(name), resolved.descriptor, manifest, resolved.config.parsed, blobs)
    }

    private suspend fun openSource(
        name: String,
        source: ImageSource,
        reference: ImageReference?,
        blobs: (PlatformFilter, ImageManifest) -> LayerBlobs,
    ): DiffSide {
        val (filter, manifestDescriptor) = resolveImage(source, selected)
        val manifest = ImageManifest.parse(runInterruptibly { source.manifest(manifestDescriptor) })
        requireContainerImage(name, manifest)
        var configBytes: ByteArray? = null
        SuspendingImageOperations.copy(
            source = source,
            sink = CollectingSink(setOf(manifest.config.digest)) { _, input -> configBytes = input.readBytes() },
            reference = reference ?: SPOOL_REFERENCE,
            platforms = filter,
            parallelism = request.parallelism,
        )
        val config =
            ImageConfig.parse(configBytes ?: throw OperationFailedException("the image has no config blob ${manifest.config.digest}"))
        return DiffSide(displayLocation(name), manifestDescriptor, manifest, config, blobs(filter, manifest))
    }

    /** Copies the layer blobs of [manifest] in [source] (picked by [filter]) into files at once: one pass over an archive. */
    private fun spool(source: ImageSource, filter: PlatformFilter, manifest: ImageManifest): Map<Digest, Path> {
        val directory = spoolDirectory()
        val files = ConcurrentHashMap<Digest, Path>()
        val wanted = manifest.layers.filter { !MediaTypes.isNonDistributable(it.mediaType) }.mapTo(HashSet()) { it.digest }
        val sink = CollectingSink(wanted) { descriptor, input ->
            val target = Files.createTempFile(directory, descriptor.digest.hex.take(SHORT_HEX), ".blob")
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING)
            files[descriptor.digest] = target
        }
        ImageOperations.copy(source, sink, SPOOL_REFERENCE, filter)
        return files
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
        spoolDir?.let { val _ = runCatching { deleteRecursively(it) } }
        failure?.let { throw it }
    }
}

/** Blobs that are files ([file] names the file of a layer): an `oci:` or `dir:` layout. */
private class FileBlobs(private val file: (Descriptor) -> Path) : LayerBlobs {
    override fun open(layer: Descriptor): InputStream = Files.newInputStream(existing(layer))

    override fun range(layer: Descriptor, offset: Long, length: Int): ByteArray = readRange(existing(layer), offset, length)

    private fun existing(layer: Descriptor): Path =
        file(layer).takeIf(Files::isRegularFile) ?: throw IOException("blob ${layer.digest} is missing from the layout")
}

/**
 * The blobs of a registry repository, streamed through the client's blob cache, if it has one ([drain] then, see
 * [openRegistryBlob]); ranges are range requests, or reads of the cached blob.
 */
private class RegistryBlobs(private val client: RegistryClient, private val repository: RepositoryRef, private val drain: Boolean) :
    LayerBlobs {
    override fun open(layer: Descriptor): InputStream = openRegistryBlob(client, repository, layer, drain)

    override fun range(layer: Descriptor, offset: Long, length: Int): ByteArray =
        client.blobRange(repository, layer, offset, length.toLong()).use { it.readNBytes(length) }
}

/** Blobs without direct access (an archive, a daemon export): all layers are spooled to files by [spool] when first needed. */
private class SpooledBlobs(private val spool: () -> Map<Digest, Path>) : LayerBlobs {
    private var files: Map<Digest, Path>? = null

    @Synchronized
    private fun file(layer: Descriptor): Path {
        val spooled = files ?: spool().also { files = it }
        return spooled[layer.digest] ?: throw IOException("blob ${layer.digest} is not part of the image")
    }

    override fun open(layer: Descriptor): InputStream = Files.newInputStream(file(layer))

    override fun range(layer: Descriptor, offset: Long, length: Int): ByteArray = readRange(file(layer), offset, length)
}

/**
 * Blobs of [delegate] that are written to [directory] while read to their end the first time, and read from there
 * afterwards ([kept] by digest, shared by both images).
 *
 * The client's blob [cache] keeps a layer itself: one it holds is read from there, and the first read of one it
 * accepts is left to it, once per diff ([leftToCache], shared by both images). A layer the cache does not accept (a
 * limit of 0 or below the layer's size) is kept here from its first read, so it is downloaded once. One it accepted
 * but did not end up keeping (a failed write, a read that stopped early) is kept here by its next read; only when
 * both images read such a layer at the same moment is it downloaded by each.
 */
private class KeepingBlobs(
    private val delegate: LayerBlobs,
    private val kept: MutableMap<Digest, Path>,
    private val directory: () -> Path,
    cache: BlobCache?,
    private val leftToCache: MutableSet<Digest>,
) : LayerBlobs {
    // a read-only view adds nothing, its layers are kept here
    private val cache = cache as? DiskBlobCache

    private fun cacheKeeps(layer: Descriptor): Boolean {
        val cache = cache ?: return false
        return cache.lookup(layer) != null || (cache.accepts(layer) && leftToCache.add(layer.digest))
    }

    override fun open(layer: Descriptor): InputStream {
        kept[layer.digest]?.let { return Files.newInputStream(it) }
        if (cacheKeeps(layer)) return delegate.open(layer)
        val input = delegate.open(layer)
        val part = try {
            Files.createTempFile(directory(), layer.digest.hex.take(SHORT_HEX), ".part")
        } catch (e: Throwable) {
            input.close()
            throw e
        }
        return TeeInputStream(input, part) { complete ->
            if (complete) {
                val target = part.resolveSibling(layer.digest.hex)
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
                kept[layer.digest] = target
            } else {
                Files.deleteIfExists(part)
            }
        }
    }

    override fun range(layer: Descriptor, offset: Long, length: Int): ByteArray =
        kept[layer.digest]?.let { readRange(it, offset, length) } ?: delegate.range(layer, offset, length)
}

/** Copies what is read from [input] to [file]; [done] is called on close, telling whether the stream was read to its end. */
private class TeeInputStream(input: InputStream, file: Path, private val done: (complete: Boolean) -> Unit) : FilterInputStream(input) {
    private val copy: OutputStream = Files.newOutputStream(file)
    private var complete = false
    private var closed = false

    override fun read(): Int {
        val value = super.read()
        if (value < 0) complete = true else copy.write(value)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val read = super.read(b, off, len)
        if (read < 0) complete = true else copy.write(b, off, read)
        return read
    }

    override fun skip(n: Long): Long {
        val buffer = ByteArray(minOf(n, HASH_BUFFER.toLong()).toInt().coerceAtLeast(1))
        val read = read(buffer, 0, buffer.size)
        return if (read < 0) 0 else read.toLong()
    }

    override fun markSupported(): Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        try {
            super.close()
        } finally {
            copy.close()
            done(complete)
        }
    }
}

private fun readRange(file: Path, offset: Long, length: Int): ByteArray = FileChannel.open(file).use { channel ->
    val buffer = ByteBuffer.allocate(length)
    var position = offset
    while (buffer.hasRemaining()) {
        val read = channel.read(buffer, position)
        if (read < 0) break
        position += read
    }
    buffer.array().copyOf(buffer.position())
}

/** The platform [selected] of [reference] (none: the default one, else the first image of the index). */
private suspend fun resolveRegistryImage(client: SuspendingRegistryClient, reference: ImageReference, selected: Platform?): ResolvedImage {
    if (selected != null) return client.images().resolve(reference, selected)
    return try {
        client.images().resolveDefault(reference)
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

private val SPOOL_REFERENCE: ImageReference = ImageReference.parse("localhost/diff:latest")
private const val SHORT_HEX = 12
private const val SIZE_PARALLELISM = 8
private const val RANGE_ATTEMPTS = 2
private const val RANGE_FAILED = "range request failed"
private const val NO_SIZE_HEADER = "its blob does not tell its size"
private const val HASH_BUFFER = 64 * 1024

/** An empty tar: two zero blocks. */
private const val EMPTY_TAR_BYTES = 1024
