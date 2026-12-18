package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.cli.service.defaultPlatformFilter
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.tar.TarUtils
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext

/** Diff classification of a filesystem entry in a given layer. */
internal enum class ChangeType {
    UNCHANGED,
    ADDED,
    MODIFIED,
    REMOVED,
}

/** Normalized metadata for a single tar entry extracted from a layer archive. */
internal data class TarFileEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val mode: Int,
    val uid: Long,
    val gid: Long,
    val isSymlink: Boolean = false,
    val linkName: String? = null,
    /** The modification time in seconds since the epoch (0 if the tar entry has none). */
    val mtime: Long = 0L,
    /** The SHA-256 of a regular file's content, only when the layer was read with content hashes (diff). */
    val contentDigest: String? = null,
)

/** Node in a layer's filesystem tree snapshot. */
@Suppress("LongParameterList") // a tar entry's attributes, one property each
internal class TreeNode(
    val name: String,
    val path: String,
    var isDir: Boolean,
    var size: Long,
    var mode: Int,
    var uid: Long,
    var gid: Long,
    var isSymlink: Boolean = false,
    var linkName: String? = null,
    var change: ChangeType = ChangeType.UNCHANGED,
    val children: MutableMap<String, TreeNode> = linkedMapOf(),
) {
    /**
     * Recomputes directory sizes as the sum of their non-removed children.
     *
     * Walks the tree iteratively with an explicit stack, so arbitrarily deep trees cannot overflow the thread stack.
     */
    fun recomputeDirSizes(): Long {
        if (!isDir) return ownSize()
        val dirs = ArrayList<TreeNode>()
        val pending = ArrayDeque<TreeNode>()
        pending.addLast(this)
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            dirs += node
            for (child in node.children.values) {
                if (child.isDir) pending.addLast(child)
            }
        }
        // Every directory precedes its descendants in [dirs], so iterating backwards sizes children first.
        for (i in dirs.indices.reversed()) {
            val dir = dirs[i]
            var sum = 0L
            for (child in dir.children.values) {
                sum += if (child.isDir) child.size else child.ownSize()
            }
            dir.size = sum
        }
        return size
    }

    private fun ownSize(): Long = if (change == ChangeType.REMOVED) 0L else size
}

/** Input layer metadata and parsed tar entries before diffing. */
internal data class LayerInput(
    val index: Int,
    val digest: String,
    /** The size of the layer blob (compressed). */
    val sizeBytes: Long,
    val command: String,
    val entries: List<TarFileEntry>,
)

/**
 * Analyzed layer with its change counts. [tree] is the layer's cumulative filesystem snapshot; it is built on demand
 * by [snapshots] and not retained per layer, so many layers over many files do not multiply memory use.
 */
@Suppress("LongParameterList") // a layer's identity and change counts, one property each
internal class AnalyzedLayer(
    val index: Int,
    val digest: String,
    val shortId: String,
    /** The uncompressed size of the files this layer adds or replaces, as dive shows it. */
    val sizeBytes: Long,
    /** The size of the layer blob in the registry: what a pull of this layer transfers. */
    val compressedSizeBytes: Long,
    val command: String,
    val addedCount: Int,
    val modifiedCount: Int,
    val removedCount: Int,
    private val position: Int,
    private val snapshots: LayerSnapshots,
) {
    /** The cumulative filesystem tree up to and including this layer, with this layer's changes marked. */
    val tree: TreeNode
        get() = snapshots.treeAt(position)
}

/** Path that contributed to wasted space (overwritten or deleted in a later layer). */
@Serializable
internal data class WastedPath(val path: String, val count: Int, val wastedBytes: Long)

/** Complete dive analysis for an image. */
internal data class DiveAnalysis(
    val imageName: String,
    val digest: String,
    val architecture: String,
    val os: String,
    val variant: String? = null,
    val totalSizeBytes: Long,
    val totalLayerBytes: Long,
    val wastedBytes: Long,
    val efficiencyPercent: Double,
    val layers: List<AnalyzedLayer>,
    val wastedPaths: List<WastedPath>,
)

/** JSON-serializable summary for `kirc dive --json` / `--ci`. */
@Serializable
internal data class DiveJsonOutput(
    val imageName: String,
    val digest: String,
    val architecture: String,
    val os: String,
    /** The uncompressed size of the final filesystem. */
    val totalSizeBytes: Long,
    /** The uncompressed size of all files in all layers, including those replaced or deleted later. */
    val totalLayerBytes: Long,
    /** The size of all layer blobs: what pulling the image transfers. */
    val compressedSizeBytes: Long,
    val wastedBytes: Long,
    val efficiencyPercent: Double,
    val layers: List<DiveLayerSummary>,
    val wastedPaths: List<WastedPath>,
)

/** JSON-serializable per-layer summary. */
@Serializable
internal data class DiveLayerSummary(
    val index: Int,
    val digest: String,
    /** The uncompressed size of the files this layer adds or replaces. */
    val sizeBytes: Long,
    /** The size of the layer blob. */
    val compressedSizeBytes: Long,
    val command: String,
    val added: Int,
    val modified: Int,
    val removed: Int,
)

internal fun DiveAnalysis.toJsonOutput(): DiveJsonOutput = DiveJsonOutput(
    imageName = imageName,
    digest = digest,
    architecture = architecture,
    os = os,
    totalSizeBytes = totalSizeBytes,
    totalLayerBytes = totalLayerBytes,
    compressedSizeBytes = layers.sumOf { it.compressedSizeBytes },
    wastedBytes = wastedBytes,
    efficiencyPercent = efficiencyPercent,
    layers = layers.map {
        DiveLayerSummary(
            index = it.index,
            digest = it.digest,
            sizeBytes = it.sizeBytes,
            compressedSizeBytes = it.compressedSizeBytes,
            command = it.command,
            added = it.addedCount,
            modified = it.modifiedCount,
            removed = it.removedCount,
        )
    },
    wastedPaths = wastedPaths,
)

internal fun formatUnixMode(mode: Int, isDir: Boolean, isSymlink: Boolean): String {
    val typeChar = when {
        isSymlink -> 'l'
        isDir -> 'd'
        else -> '-'
    }
    val chars = CharArray(10)
    chars[0] = typeChar
    val bits = intArrayOf(
        0b100_000_000,
        0b010_000_000,
        0b001_000_000,
        0b000_100_000,
        0b000_010_000,
        0b000_001_000,
        0b000_000_100,
        0b000_000_010,
        0b000_000_001,
    )
    val perms = charArrayOf('r', 'w', 'x', 'r', 'w', 'x', 'r', 'w', 'x')
    for (i in bits.indices) {
        chars[i + 1] = if ((mode and bits[i]) != 0) perms[i] else '-'
    }
    return String(chars)
}

/** Thrown when a layer exceeds one of the [DiveLimits] guarding memory use during analysis. */
internal class DiveLimitExceededException(message: String) : IllegalStateException(message)

/**
 * Memory guards for `kirc dive`, shared by all layers of one analysis.
 *
 * Every tar header of every layer is retained until the analysis is built, and tar headers compress extremely well,
 * so an untrusted image could otherwise expand a tiny layer into tens of millions of entries or very long PAX paths.
 * [maxEntries] caps the total number of entries across all layers and [maxPathLength] caps the length of a single
 * entry path; exceeding either fails the analysis with a [DiveLimitExceededException]. Thread-safe.
 */
internal class DiveLimits(val maxEntries: Long = DEFAULT_MAX_ENTRIES, val maxPathLength: Int = DEFAULT_MAX_PATH_LENGTH) {
    private val entries = AtomicLong()

    init {
        require(maxEntries >= 1) { "maxEntries must be at least 1" }
        require(maxPathLength >= 1) { "maxPathLength must be at least 1" }
    }

    /** Checks [path] against [maxPathLength] and reserves one entry from the shared [maxEntries] budget. */
    fun claimEntry(path: String) {
        if (path.length > maxPathLength) {
            throw DiveLimitExceededException(
                "Layer entry path is ${path.length} characters long, exceeding the limit of $maxPathLength " +
                    "(raise it with --max-path-length)",
            )
        }
        if (entries.incrementAndGet() > maxEntries) {
            throw DiveLimitExceededException(
                "Image has more than $maxEntries layer entries in total (raise the limit with --max-entries)",
            )
        }
    }

    companion object {
        /** Default total entry cap across all layers of an image. */
        const val DEFAULT_MAX_ENTRIES: Long = 5_000_000L

        /** Default cap on a single entry path length (PATH_MAX is 4096 on Linux). */
        const val DEFAULT_MAX_PATH_LENGTH: Int = 4096
    }
}

/** Deepest normalized tar path (in components) that `kirc dive` accepts. */
internal const val MAX_TAR_PATH_DEPTH = 256

/**
 * Reads all entries of an uncompressed layer tar, charging each one against the shared [limits].
 *
 * Entries whose normalized path has more than [MAX_TAR_PATH_DEPTH] components are skipped with a warning on stderr:
 * such paths cannot exist on a real Linux filesystem, and keeping them would make the per-layer trees grow
 * quadratically in memory. Paths longer than [DiveLimits.maxPathLength] fail the analysis.
 */
internal fun readTarEntries(
    input: InputStream,
    limits: DiveLimits = DiveLimits(),
    maxEntries: Long = limits.maxEntries,
    hashContent: Boolean = false,
): List<TarFileEntry> {
    val entries = ArrayList<TarFileEntry>()
    var skipped = 0
    BoundedTarInputStream(BufferedInputStream(input), limits.maxPathLength).use { tar ->
        while (true) {
            val entry = tar.nextEntry ?: break
            if (entries.size >= maxEntries) {
                throw DiveLimitExceededException(
                    "Layer has more than $maxEntries filesystem entries (raise the limit with --max-entries)",
                )
            }
            val normalized = normalizeTarPath(entry.name) ?: continue
            limits.claimEntry(normalized)
            if (!isWithinTarPathDepth(normalized)) {
                skipped++
                continue
            }
            val linkName = entry.linkName?.takeIf { it.isNotEmpty() }
            if (linkName != null && linkName.length > limits.maxPathLength) {
                throw DiveLimitExceededException(
                    "Symlink target of '$normalized' is ${linkName.length} characters long, exceeding the limit of " +
                        "${limits.maxPathLength} (raise it with --max-path-length)",
                )
            }
            val slash = normalized.lastIndexOf('/')
            val name = if (slash >= 0) normalized.substring(slash + 1) else normalized
            val isDir = entry.isDirectory
            val isSymlink = entry.isSymbolicLink
            val size = if (isDir || isSymlink) 0L else entry.size.coerceAtLeast(0L)
            val defaultMode = if (isDir) 0b111_101_101 else 0b110_100_100
            val mode = if (entry.mode != 0) entry.mode else defaultMode
            entries += TarFileEntry(
                path = normalized,
                name = name,
                isDir = isDir,
                size = size,
                mode = mode,
                uid = entry.longUserId,
                gid = entry.longGroupId,
                isSymlink = isSymlink,
                linkName = linkName,
                mtime = entry.lastModifiedTime?.to(TimeUnit.SECONDS) ?: 0L,
                contentDigest = if (hashContent && entry.isFile && !entry.isLink) sha256Hex(tar) else null,
            )
        }
    }
    if (skipped > 0) {
        System.err.println(
            "warning: skipped ${plural(skipped, "tar entry", "tar entries")} with a path deeper than " +
                "$MAX_TAR_PATH_DEPTH levels",
        )
    }
    return entries
}

/**
 * A tar stream that refuses oversized metadata headers before commons-compress buffers their data whole, as large as
 * the header declares: a GNU long name or long link (`L`, `K`) longer than [maxPathLength] plus [LONG_NAME_SLACK] (the
 * path would be rejected by the [DiveLimits] anyway), a PAX header (`x`, `X`, `g`) larger than [MAX_PAX_HEADER], and
 * more than [MAX_METADATA_HEADERS] of them in one layer. Each header record is checked when it is read.
 */
internal class BoundedTarInputStream(input: InputStream, private val maxPathLength: Int) : TarArchiveInputStream(input) {
    private var metadataBytes = 0L

    override fun readRecord(): ByteArray? = super.readRecord()?.also(::checkMetadataHeader)

    private fun checkMetadataHeader(record: ByteArray) {
        val type = record[TAR_TYPE_OFFSET]
        val longName = type == TarConstants.LF_GNUTYPE_LONGNAME || type == TarConstants.LF_GNUTYPE_LONGLINK
        val pax = type == TarConstants.LF_PAX_EXTENDED_HEADER_LC || type == TarConstants.LF_PAX_EXTENDED_HEADER_UC ||
            type == TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER
        if (!longName && !pax) return
        // a size the stream cannot parse is left to it to report
        val size = try {
            TarUtils.parseOctalOrBinary(record, TAR_SIZE_OFFSET, TarConstants.SIZELEN)
        } catch (_: IllegalArgumentException) {
            return
        }
        if (longName && size > maxPathLength + LONG_NAME_SLACK) {
            throw DiveLimitExceededException(
                "Layer has a long name header of $size bytes, exceeding the path limit of $maxPathLength " +
                    "(raise it with --max-path-length)",
            )
        }
        if (pax && size > MAX_PAX_HEADER) {
            throw DiveLimitExceededException("Layer has a PAX header of $size bytes, at most $MAX_PAX_HEADER are allowed")
        }
        metadataBytes += size
        if (metadataBytes > MAX_METADATA_HEADERS) {
            throw DiveLimitExceededException("Layer has more than ${MAX_METADATA_HEADERS shr 20} MiB of tar metadata headers")
        }
    }

    private companion object {
        const val TAR_SIZE_OFFSET = 124
        const val TAR_TYPE_OFFSET = 156

        /** Room for the prefixes ("./", "/") that a normalized path loses and the trailing NUL of a long name. */
        const val LONG_NAME_SLACK = 512

        /** The largest PAX header accepted (the bound the library's own archive reader uses). */
        const val MAX_PAX_HEADER = 1L shl 20

        /** The most metadata header bytes accepted in one layer. */
        const val MAX_METADATA_HEADERS = 64L shl 20
    }
}

private fun isWithinTarPathDepth(path: String): Boolean {
    var depth = 1
    for (c in path) {
        if (c == '/' && ++depth > MAX_TAR_PATH_DEPTH) return false
    }
    return true
}

/**
 * Normalizes a tar entry name to a relative path by stripping leading `./` and `/` and trailing `/`.
 * Backslashes are kept verbatim: in POSIX tar names they are ordinary filename characters
 * (e.g. systemd escaped unit names such as `system-systemd\\x2dcryptsetup.slice`).
 * Returns `null` for the archive root.
 */
internal fun normalizeTarPath(raw: String): String? {
    var path = raw
    while (path.startsWith("./")) path = path.removePrefix("./")
    while (path.startsWith("/")) path = path.removePrefix("/")
    while (path.endsWith("/")) path = path.dropLast(1)
    if (path.isEmpty() || path == ".") return null
    return path
}

/**
 * Decompresses a layer with the library's decoder ([Compression.decompress]): gzip, zstd (also with leading skippable
 * frames, a zstd window above 128 MiB is rejected with a [CorruptArchiveException]) or none,
 * detected from the magic bytes.
 */
internal fun decompressLayerStream(raw: InputStream): InputStream = Compression.decompress(raw)

/**
 * Picks the image of an OCI layout `index.json` to analyse, mirroring the root selection every other `oci:` command uses:
 * the entry named [tag] (by `org.opencontainers.image.ref.name` or `io.containerd.image.name`), or, without a tag, the
 * only entry. A layout holding several images without a tag is rejected with the available names instead of silently
 * analysing an arbitrary one.
 */
internal fun selectOciLayoutRoot(entries: List<Descriptor>, directory: Path, tag: String?): Descriptor {
    fun names() = entries.joinToString { entry ->
        entry.annotations[Annotations.CONTAINERD_IMAGE_NAME] ?: entry.annotations[Annotations.REF_NAME] ?: entry.digest.toString()
    }
    if (tag != null) {
        return entries.firstOrNull {
            it.annotations[Annotations.REF_NAME] == tag || it.annotations[Annotations.CONTAINERD_IMAGE_NAME] == tag
        } ?: throw IllegalArgumentException("no image named $tag in $directory, available: ${names()}")
    }
    require(entries.isNotEmpty()) { "Empty index.json in OCI layout $directory" }
    return entries.singleOrNull()
        ?: throw IllegalArgumentException("$directory holds ${entries.size} images, name the one to analyse: ${names()}")
}

@Suppress("LongParameterList") // the image and the dive options of the command line
internal suspend fun analyzeOciLayout(
    imageName: String,
    directory: Path,
    tag: String?,
    selectedPlatform: Platform?,
    parallelism: Int,
    limits: DiveLimits = DiveLimits(),
): DiveAnalysis {
    val indexBytes = Files.readAllBytes(directory.resolve("index.json"))
    val index = ImageIndex.parse(indexBytes)
    val rootDesc = selectOciLayoutRoot(index.manifests, directory, tag)

    fun blobPath(desc: Descriptor): Path = directory.resolve("blobs").resolve(desc.digest.algorithm.value).resolve(desc.digest.hex)

    val layoutSource = object : ImageSource {
        override fun root(): Descriptor = rootDesc

        override fun manifest(descriptor: Descriptor): ByteArray = readVerifiedBlob(blobPath(descriptor), descriptor)

        override fun blob(descriptor: Descriptor): BlobSource = BlobSource.of(blobPath(descriptor), descriptor.digest)
    }
    val (_, manifestDesc) = resolveImage(layoutSource, selectedPlatform)
    val manifest = ImageManifest.parse(layoutSource.manifest(manifestDesc))
    requireContainerImage(imageName, manifest)
    val configBytes = readVerifiedBlob(blobPath(manifest.config), manifest.config)
    val config = ImageConfig.parse(configBytes)
    return analyzeLayersFromFiles(
        imageName = imageName,
        manifestDesc = manifestDesc,
        manifest = manifest,
        config = config,
        parallelism = parallelism,
        limits = limits,
    ) { layerDesc ->
        openVerifiedBlob(blobPath(layerDesc), layerDesc)
    }
}

internal suspend fun analyzeDirLayout(
    imageName: String,
    directory: Path,
    selectedPlatform: Platform?,
    parallelism: Int,
    limits: DiveLimits = DiveLimits(),
): DiveAnalysis {
    val dirSource = DirImageSource(directory)
    val (_, manifestDesc) = resolveImage(dirSource, selectedPlatform)
    val manifest = ImageManifest.parse(verifyBytes(dirSource.manifest(manifestDesc), manifestDesc))
    requireContainerImage(imageName, manifest)
    val configBytes = readVerifiedBlob(directory.resolve(manifest.config.digest.hex), manifest.config)
    val config = ImageConfig.parse(configBytes)
    return analyzeLayersFromFiles(
        imageName = imageName,
        manifestDesc = manifestDesc,
        manifest = manifest,
        config = config,
        parallelism = parallelism,
        limits = limits,
    ) { layerDesc ->
        openVerifiedBlob(directory.resolve(layerDesc.digest.hex), layerDesc)
    }
}

/**
 * Throws a [OperationFailedException] unless [manifest] is a container image: an image config and tar layers (plain, gzip or
 * zstd, also foreign ones). An artifact such as a signature or an attestation (an empty or custom config, JSON layers)
 * would otherwise be analysed as an empty image with 100% efficiency, which passes a `--ci` gate.
 */
internal fun requireContainerImage(imageName: String, manifest: ImageManifest) {
    val configType = manifest.config.mediaType
    val nonTarLayer = manifest.layers.firstOrNull { !isTarLayer(it.mediaType) }
    if (configType != MediaTypes.OCI_CONFIG && configType != MediaTypes.DOCKER_CONFIG) {
        val type = manifest.artifactType ?: configType
        throw OperationFailedException("${sanitizeForTerminal(imageName)} is an artifact ($type), not a container image")
    }
    if (nonTarLayer != null) {
        val type = manifest.artifactType ?: nonTarLayer.mediaType
        throw OperationFailedException("${sanitizeForTerminal(imageName)} is an artifact ($type), not a container image")
    }
}

/** Whether [mediaType] is a tar layer (`...tar`, `...tar+gzip`, `...tar.gzip`, `...tar+zstd`, ...) of OCI or Docker. */
private fun isTarLayer(mediaType: String): Boolean = TAR_LAYER.matches(mediaType)

private val TAR_LAYER = Regex("""application/vnd\.(oci\.image\.layer|docker\.image\.rootfs)\.[a-z0-9.]*tar([+.][a-z0-9]+)?""")

/**
 * Opens a local layout blob so that it is checked against [descriptor]: a truncated, oversized or tampered file
 * throws [DigestMismatchException] while reading or on close (close drains the rest and verifies it,
 * because tar readers stop at the end-of-archive marker or at a header-aligned EOF).
 */
private fun openVerifiedBlob(path: Path, descriptor: Descriptor): DigestingInputStream =
    DigestingInputStream(Files.newInputStream(path), descriptor.digest, descriptor.size)

private fun readVerifiedBlob(path: Path, descriptor: Descriptor): ByteArray = openVerifiedBlob(path, descriptor).use { it.readAllBytes() }

private fun verifyBytes(bytes: ByteArray, descriptor: Descriptor): ByteArray =
    DigestingInputStream(bytes.inputStream(), descriptor.digest, descriptor.size).use { it.readAllBytes() }

/**
 * Analyzes an image from a [source] that owns temporary resources, such as the spooled `docker save` tar behind a
 * `DaemonImageSource`, and closes [source] afterwards, whether the analysis succeeds or fails.
 */
@Suppress("LongParameterList") // the image and the dive options of the command line
internal suspend fun <S> analyzeOwnedImageSource(
    imageName: String,
    source: S,
    reference: ImageReference?,
    selectedPlatform: Platform?,
    parallelism: Int,
    limits: DiveLimits = DiveLimits(),
): DiveAnalysis where S : ImageSource, S : AutoCloseable = source.use {
    analyzeImageSource(imageName, it, reference, selectedPlatform, parallelism, limits)
}

@Suppress("LongParameterList") // the image and the dive options of the command line
internal suspend fun analyzeImageSource(
    imageName: String,
    source: ImageSource,
    reference: ImageReference?,
    selectedPlatform: Platform?,
    parallelism: Int,
    limits: DiveLimits = DiveLimits(),
): DiveAnalysis {
    val (filter, manifestDesc) = resolveImage(source, selectedPlatform)
    val manifest = ImageManifest.parse(source.manifest(manifestDesc))
    requireContainerImage(imageName, manifest)
    val layerDigests = manifest.layers.map { it.digest }.toSet()
    val sink = DiveImageSink(manifest.config.digest, layerDigests, limits)
    // the filter resolveImage() used picks the same image again, so the sink gets exactly its config and layers
    SuspendingImageOperations.copy(
        source = source,
        sink = sink,
        reference = reference ?: ImageReference.parse("localhost/dive:latest"),
        platforms = filter,
        parallelism = parallelism,
    )
    return sink.buildAnalysis(imageName, manifestDesc, manifest)
}

private class DiveImageSink(private val configDigest: Digest, private val layerDigests: Set<Digest>, private val limits: DiveLimits) :
    ImageSink {
    private val configs = ConcurrentHashMap<Digest, ByteArray>()
    private val layerEntries = ConcurrentHashMap<Digest, List<TarFileEntry>>()

    override fun contains(descriptor: Descriptor): Boolean =
        configs.containsKey(descriptor.digest) || layerEntries.containsKey(descriptor.digest)

    override fun writeBlob(descriptor: Descriptor, content: InputStream) {
        when (descriptor.digest) {
            configDigest -> {
                configs[descriptor.digest] = content.readBytes()
            }

            in layerDigests -> {
                decompressLayerStream(content).use { decompressed ->
                    layerEntries[descriptor.digest] = readTarEntries(decompressed, limits)
                    drainQuietly(decompressed)
                }
                drainQuietly(content)
            }

            else -> {
                drainQuietly(content)
            }
        }
    }

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) = Unit

    override fun finish(reference: ImageReference, root: Descriptor) = Unit

    fun buildAnalysis(imageName: String, manifestDesc: Descriptor, manifest: ImageManifest): DiveAnalysis {
        val configBytes = configs[manifest.config.digest]
            ?: throw OperationFailedException("Missing config blob ${manifest.config.digest}")
        val config = ImageConfig.parse(configBytes)
        val nonEmptyCommands = config.history.filter { !it.emptyLayer }.map { it.createdBy?.trim().orEmpty() }
        val layerInputs = manifest.layers.mapIndexed { index, layerDesc ->
            LayerInput(
                index = index,
                digest = layerDesc.digest.toString(),
                sizeBytes = layerDesc.size,
                command = layerCommand(layerDesc, nonEmptyCommands, index),
                entries = layerEntries[layerDesc.digest].orEmpty(),
            )
        }
        return buildDiveAnalysis(
            imageName = imageName,
            digest = manifestDesc.digest.toString(),
            architecture = config.architecture,
            os = config.os,
            layers = layerInputs,
            maxEntries = limits.maxEntries,
            variant = variantOf(config, manifestDesc),
        )
    }
}

/** The command shown for layer [index]: from the config history, or a note for a foreign layer, which is never downloaded. */
internal fun layerCommand(layer: Descriptor, nonEmptyCommands: List<String>, index: Int): String = when {
    MediaTypes.isNonDistributable(layer.mediaType) -> FOREIGN_LAYER_COMMAND
    else -> nonEmptyCommands.getOrNull(index) ?: "(layer $index)"
}

private const val FOREIGN_LAYER_COMMAND = "(foreign layer, not downloaded)"

private fun drainQuietly(input: InputStream) {
    val buf = ByteArray(8192)
    val _ = runCatching {
        while (input.read(buf) != -1) {
            // drain
        }
    }
}

/**
 * The image manifest of [source] to analyse and the [PlatformFilter] that picks it, chosen by the library's own
 * resolution (as `kirc pull` and `kirc cp` choose): index entries without platform get the platform of their config,
 * nested indexes are flattened, attestations and artifacts are skipped. With [selectedPlatform], the best match of
 * [PlatformMatcher.only] (a single image manifest must match it), failing with [PlatformNotFoundException]; without,
 * the best match of the CLI's [defaultPlatformFilter], else the first image of the index.
 *
 * A single image manifest whose root descriptor (its `index.json` or archive index entry) carries a platform matching
 * [selectedPlatform] is taken as it is, like a registry index entry: its config may name a less specific platform,
 * e.g. an arm/v6 image whose config has no variant (which normalizes to arm/v7).
 */
internal suspend fun resolveImage(source: ImageSource, selectedPlatform: Platform?): Pair<PlatformFilter, Descriptor> {
    if (selectedPlatform != null) {
        val root = source.root()
        val rootPlatform = root.platform
        if (!MediaTypes.isIndex(root.mediaType) && rootPlatform != null && PlatformMatcher.only(selectedPlatform).matches(rootPlatform)) {
            return PlatformFilter.all() to resolveWith(source, PlatformFilter.all())
        }
        val filter = PlatformFilter.single(selectedPlatform)
        return filter to resolveWith(source, filter)
    }
    return try {
        val filter = defaultPlatformFilter()
        filter to resolveWith(source, filter)
    } catch (e: PlatformNotFoundException) {
        val first = e.available.firstOrNull() ?: throw OperationFailedException("No image manifest found in image index")
        val filter = PlatformFilter.single(first)
        filter to resolveWith(source, filter)
    }
}

/** The root of the graph the library builds for [source] and [filter]: a copy into a sink that holds every blob already. */
private suspend fun resolveWith(source: ImageSource, filter: PlatformFilter): Descriptor {
    val sink = ResolvingSink()
    SuspendingImageOperations.copy(
        source = source,
        sink = sink,
        reference = ImageReference.parse("localhost/dive:latest"),
        platforms = filter,
        parallelism = 1,
    )
    return sink.root ?: throw OperationFailedException("No image manifest found")
}

/** Claims to hold every blob, so a copy into it only resolves the image graph and reads no blob; remembers its root. */
private class ResolvingSink : ImageSink {
    @Volatile
    var root: Descriptor? = null

    override fun contains(descriptor: Descriptor): Boolean = true

    override fun writeBlob(descriptor: Descriptor, content: InputStream) = drainQuietly(content)

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) = Unit

    override fun finish(reference: ImageReference, root: Descriptor) {
        this.root = root
    }
}

@Suppress("LongParameterList") // the image's manifest and config, the dive options and the layer opener
private suspend fun analyzeLayersFromFiles(
    imageName: String,
    manifestDesc: Descriptor,
    manifest: ImageManifest,
    config: ImageConfig,
    parallelism: Int,
    limits: DiveLimits,
    openLayer: (Descriptor) -> DigestingInputStream,
): DiveAnalysis = coroutineScope {
    val nonEmptyCommands = config.history.filter { !it.emptyLayer }.map { it.createdBy?.trim().orEmpty() }
    val gate = Semaphore(parallelism.coerceAtLeast(1))
    val layerInputs = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("kirc-dive-", 0).factory())
        .asCoroutineDispatcher()
        .use { virtualDispatcher ->
            manifest.layers.mapIndexed { index, layerDesc ->
                async(virtualDispatcher) {
                    gate.withPermit {
                        // a foreign layer is never downloaded (the library leaves it out), so there is nothing to open
                        val foreign = MediaTypes.isNonDistributable(layerDesc.mediaType)
                        val entries = if (foreign) {
                            emptyList()
                        } else {
                            // a cancel (Ctrl+C, SIGTERM) interrupts the read: the file streams ignore interrupts, so
                            // the stream checks for one on every read
                            runInterruptibly(EmptyCoroutineContext) { readLayerEntries(openLayer(layerDesc), limits) }
                        }
                        val command = layerCommand(layerDesc, nonEmptyCommands, index)
                        LayerInput(
                            index = index,
                            digest = layerDesc.digest.toString(),
                            sizeBytes = layerDesc.size,
                            command = command,
                            entries = entries,
                        )
                    }
                }
            }.awaitAll()
        }

    buildDiveAnalysis(
        imageName = imageName,
        digest = manifestDesc.digest.toString(),
        architecture = config.architecture,
        os = config.os,
        layers = layerInputs,
        maxEntries = limits.maxEntries,
        variant = variantOf(config, manifestDesc),
    )
}

/** The variant of the analysed image: the config's, else that of the index entry [manifestDesc] for the same os/architecture. */
private fun variantOf(config: ImageConfig, manifestDesc: Descriptor): String? = config.variant?.takeIf { it.isNotEmpty() }
    ?: manifestDesc.platform?.takeIf { it.os == config.os && it.architecture == config.architecture }?.variant

/**
 * The entries of the layer [raw], verified against its digest on close. A failed read (also an interrupt) aborts [raw]
 * instead of closing it, as closing would read the whole rest of the layer to verify it first; so the tar reader and
 * the decompressor, which close their input, get a view of [raw] that leaves it open.
 */
@Suppress("TooGenericExceptionCaught") // any failure, also an interrupt, aborts the stream and is rethrown
private fun readLayerEntries(raw: DigestingInputStream, limits: DiveLimits): List<TarFileEntry> {
    val entries = try {
        readLayerTar(raw, limits)
    } catch (e: Throwable) {
        raw.abort()
        throw e
    }
    // reads the rest of the layer and verifies it
    raw.close()
    return entries
}

/**
 * The entries of the layer tar [raw] (plain, gzip or zstd), charged against [limits]. [raw] is left open (the caller
 * closes and verifies it); the rest of the decompressed stream after the end-of-archive marker is not read.
 */
internal fun readLayerTar(raw: InputStream, limits: DiveLimits, hashContent: Boolean = false): List<TarFileEntry> {
    val unclosable = object : FilterInputStream(raw.checkingInterrupts()) {
        override fun close() = Unit
    }
    return decompressLayerStream(unclosable).use { readTarEntries(it, limits, hashContent = hashContent) }
}

/** The SHA-256 (hex) of the rest of the current tar entry's content in [input]. */
private fun sha256Hex(input: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(HASH_BUFFER_SIZE)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    return digest.digest().toHexString()
}

private const val HASH_BUFFER_SIZE = 64 * 1024

/**
 * The final filesystem of an image whose layers hold [layers] (base first): every path that exists after all layers
 * were applied with their whiteouts and opaque directories, sorted by path. The directory holding a whiteout exists
 * (as on an overlay filesystem), also when the layer does not list it and nothing else is left in it.
 */
internal fun finalFilesystem(layers: List<List<TarFileEntry>>): TreeMap<String, TarFileEntry> {
    val files = TreeMap<String, TarFileEntry>()
    for ((index, entries) in layers.withIndex()) {
        applyLayer(LayerInput(index, "", 0L, "", entries), files, stats = null)
        for (entry in entries) {
            if (!entry.name.startsWith(".wh.")) continue
            var parent = entry.path.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && parent !in files) {
                files[parent] = TarFileEntry(parent, parent.substringAfterLast('/'), isDir = true, 0L, 0b111_101_101, 0L, 0L)
                parent = parent.substringBeforeLast('/', "")
            }
        }
    }
    return files
}

/** Accumulates wasted-space statistics while layers are applied in order. */
private class WasteStats {
    val wastedByPath = HashMap<String, Long>()
    val countByPath = HashMap<String, Int>()
    var totalLayerBytes = 0L
}

/** The changes one layer made to the cumulative filesystem: change type per path and the entries it removed. */
private class LayerDelta(val changes: Map<String, ChangeType>, val removedEntries: Map<String, TarFileEntry>)

/**
 * Applies [layer] on top of [currentFiles] (the cumulative filesystem of all earlier layers) and returns what changed.
 * When [stats] is given, wasted space and layer bytes are recorded in it.
 */
private class PartitionedLayerEntries(val opaqueDirs: List<String>, val whiteouts: List<String>, val regularEntries: List<TarFileEntry>)

private fun partitionLayerEntries(entries: List<TarFileEntry>): PartitionedLayerEntries {
    val opaqueDirs = ArrayList<String>()
    val whiteouts = ArrayList<String>()
    val regularEntries = ArrayList<TarFileEntry>()
    for (entry in entries) {
        when {
            entry.name == ".wh..wh..opq" -> opaqueDirs += entry.path.substringBeforeLast('/', "")

            entry.name.startsWith(".wh.") -> {
                val targetName = entry.name.removePrefix(".wh.")
                val parent = entry.path.substringBeforeLast('/', "")
                whiteouts += if (parent.isEmpty()) targetName else "$parent/$targetName"
            }

            else -> regularEntries += entry
        }
    }
    return PartitionedLayerEntries(opaqueDirs, whiteouts, regularEntries)
}

private fun WasteStats.recordOverwrite(path: String, prev: TarFileEntry) {
    if (!prev.isDir && prev.size > 0L) {
        wastedByPath[path] = (wastedByPath[path] ?: 0L) + prev.size
    }
    countByPath[path] = (countByPath[path] ?: 1) + 1
}

private fun applyLayer(layer: LayerInput, currentFiles: TreeMap<String, TarFileEntry>, stats: WasteStats?): LayerDelta {
    val changesInLayer = LinkedHashMap<String, ChangeType>()
    val removedEntries = LinkedHashMap<String, TarFileEntry>()
    val partitioned = partitionLayerEntries(layer.entries)

    fun removeEntry(path: String, prev: TarFileEntry) {
        stats?.recordOverwrite(path, prev)
        removedEntries[path] = prev
        changesInLayer[path] = ChangeType.REMOVED
    }

    fun removeSubtree(dir: String) {
        val subtree = if (dir.isEmpty()) currentFiles else currentFiles.subMap("$dir/", "${dir}0")
        for ((path, prev) in subtree) {
            removeEntry(path, prev)
        }
        subtree.clear()
    }

    fun markRemoved(targetPath: String, includeSelf: Boolean = true) {
        if (includeSelf) currentFiles.remove(targetPath)?.let { removeEntry(targetPath, it) }
        // A bare ".wh." at the root yields an empty target; it must not wipe the whole filesystem.
        if (targetPath.isNotEmpty()) removeSubtree(targetPath)
    }

    for (dir in partitioned.opaqueDirs) {
        removeSubtree(dir)
    }
    for (targetPath in partitioned.whiteouts) {
        markRemoved(targetPath)
    }

    for (entry in partitioned.regularEntries) {
        applyRegularEntry(entry, currentFiles, changesInLayer, removedEntries, stats, ::markRemoved)
    }
    return LayerDelta(changesInLayer, removedEntries)
}

@Suppress("LongParameterList") // the mutable state of one layer's pass over its tar entries
private fun applyRegularEntry(
    entry: TarFileEntry,
    currentFiles: TreeMap<String, TarFileEntry>,
    changesInLayer: MutableMap<String, ChangeType>,
    removedEntries: MutableMap<String, TarFileEntry>,
    stats: WasteStats?,
    markRemoved: (String, Boolean) -> Unit,
) {
    if (stats != null && !entry.isDir && !entry.isSymlink) {
        stats.totalLayerBytes += entry.size
    }
    // Overlay semantics without whiteouts: a non-directory replaces a whole lower directory tree,
    // and an entry below a lower non-directory replaces that non-directory (implicit parent dir).
    if (currentFiles[entry.path]?.isDir == true && !entry.isDir) {
        markRemoved(entry.path, false)
    }
    var ancestor = entry.path.substringBeforeLast('/', "")
    while (ancestor.isNotEmpty()) {
        val existing = currentFiles[ancestor]
        if (existing != null && !existing.isDir) markRemoved(ancestor, true)
        ancestor = ancestor.substringBeforeLast('/', "")
    }
    val prev = currentFiles[entry.path]
    val wasRemovedInSameLayer = removedEntries.containsKey(entry.path)
    if (prev != null && prev.isUnchangedDirectory(entry)) {
        // Layer tars repeat every parent directory of each added file; such re-listed
        // directories are only a change when their type or metadata differs (like dive).
        currentFiles[entry.path] = entry
        return
    }
    if (prev != null) {
        stats?.recordOverwrite(entry.path, prev)
        changesInLayer[entry.path] = ChangeType.MODIFIED
    } else if (wasRemovedInSameLayer) {
        removedEntries.remove(entry.path)
        changesInLayer[entry.path] = ChangeType.MODIFIED
    } else {
        if (stats != null) {
            stats.countByPath[entry.path] = (stats.countByPath[entry.path] ?: 0) + 1
        }
        changesInLayer[entry.path] = ChangeType.ADDED
    }
    currentFiles[entry.path] = entry
}

/** Builds the tree of the cumulative filesystem [currentFiles], marking the changes of [delta]. */
private fun buildLayerTree(currentFiles: Map<String, TarFileEntry>, delta: LayerDelta): TreeNode {
    val root = TreeNode(
        name = "/",
        path = "",
        isDir = true,
        size = 0L,
        mode = 0b111_101_101,
        uid = 0L,
        gid = 0L,
        change = ChangeType.UNCHANGED,
    )

    fun ensureParentDirs(path: String): TreeNode {
        var node = root
        var start = 0
        while (true) {
            val end = path.indexOf('/', start)
            if (end < 0) break
            val part = path.substring(start, end)
            start = end + 1
            // The directory's full path is only materialized when its node is actually created.
            node = node.children.getOrPut(part) {
                TreeNode(
                    name = part,
                    path = path.substring(0, end),
                    isDir = true,
                    size = 0L,
                    mode = 0b111_101_101,
                    uid = 0L,
                    gid = 0L,
                    change = ChangeType.UNCHANGED,
                )
            }
        }
        return node
    }

    for ((path, entry) in currentFiles) {
        val parent = ensureParentDirs(path)
        val change = delta.changes[path] ?: ChangeType.UNCHANGED
        val existing = parent.children[entry.name]
        if (existing != null) {
            existing.isDir = entry.isDir
            existing.size = entry.size
            existing.mode = entry.mode
            existing.uid = entry.uid
            existing.gid = entry.gid
            existing.isSymlink = entry.isSymlink
            existing.linkName = entry.linkName
            existing.change = change
        } else {
            parent.children[entry.name] = TreeNode(
                name = entry.name,
                path = entry.path,
                isDir = entry.isDir,
                size = entry.size,
                mode = entry.mode,
                uid = entry.uid,
                gid = entry.gid,
                isSymlink = entry.isSymlink,
                linkName = entry.linkName,
                change = change,
            )
        }
    }

    for ((path, entry) in delta.removedEntries) {
        val parent = ensureParentDirs(path)
        if (entry.name !in parent.children) {
            parent.children[entry.name] = TreeNode(
                name = entry.name,
                path = entry.path,
                isDir = entry.isDir,
                size = entry.size,
                mode = entry.mode,
                uid = entry.uid,
                gid = entry.gid,
                isSymlink = entry.isSymlink,
                linkName = entry.linkName,
                change = ChangeType.REMOVED,
            )
        }
    }

    root.recomputeDirSizes()
    return root
}

/**
 * Builds per-layer snapshot trees on demand. Only each layer's own tar entries are kept; the cumulative tree of a
 * layer is rebuilt by replaying the layers up to it, and only the few most recently used trees are retained, so
 * memory stays proportional to the number of entries instead of layers x files.
 */
internal class LayerSnapshots(private val layers: List<LayerInput>) {
    private var replayedUpTo = -1
    private var replayedFiles = TreeMap<String, TarFileEntry>()
    private val cache = object : LinkedHashMap<Int, TreeNode>(CACHE_SIZE + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, TreeNode>): Boolean = size > CACHE_SIZE
    }

    /** Returns the cumulative filesystem tree of the layer at [position], building it if it is not cached. */
    @Synchronized
    fun treeAt(position: Int): TreeNode {
        cache[position]?.let { return it }
        require(position in layers.indices) { "No layer at position $position" }
        if (position <= replayedUpTo) {
            replayedFiles = TreeMap()
            replayedUpTo = -1
        }
        while (replayedUpTo < position - 1) {
            replayedUpTo++
            applyLayer(layers[replayedUpTo], replayedFiles, stats = null)
        }
        val delta = applyLayer(layers[position], replayedFiles, stats = null)
        replayedUpTo = position
        val tree = buildLayerTree(replayedFiles, delta)
        cache[position] = tree
        return tree
    }

    private companion object {
        const val CACHE_SIZE = 2
    }
}

/**
 * Diffs [layers] in order and returns the analysis. Per-layer trees are not built here; [AnalyzedLayer.tree] builds
 * them on demand. Fails with [DiveLimitExceededException] when the layers hold more than [maxEntries] tar entries.
 */
@Suppress("LongParameterList") // the image's identity, its layers and the entry limit
internal fun buildDiveAnalysis(
    imageName: String,
    digest: String,
    architecture: String,
    os: String,
    layers: List<LayerInput>,
    maxEntries: Long = DiveLimits.DEFAULT_MAX_ENTRIES,
    variant: String? = null,
): DiveAnalysis {
    val totalEntries = layers.sumOf { it.entries.size.toLong() }
    if (totalEntries > maxEntries) {
        throw DiveLimitExceededException(
            "Image has $totalEntries filesystem entries across ${layers.size} layers, more than the $maxEntries " +
                "kirc dive can analyze (raise the limit with --max-entries)",
        )
    }
    // Sorted so that whiteouts can drop a path and its whole subtree as one key range (O(log F + removed))
    // instead of scanning every known path per whiteout. All keys under "dir/" sort within ["dir/", "dir0"),
    // because '0' is the character right after '/'.
    val currentFiles = TreeMap<String, TarFileEntry>()
    val stats = WasteStats()
    val wastedByPath = stats.wastedByPath
    val countByPath = stats.countByPath
    val snapshots = LayerSnapshots(layers)
    val analyzedLayers = ArrayList<AnalyzedLayer>(layers.size)

    for ((position, layer) in layers.withIndex()) {
        val changes = applyLayer(layer, currentFiles, stats).changes.values
        analyzedLayers += AnalyzedLayer(
            index = layer.index,
            digest = layer.digest,
            shortId = layer.digest.removePrefix("sha256:").take(12),
            sizeBytes = layer.entries.filter { !it.isDir && !it.isSymlink }.sumOf { it.size },
            compressedSizeBytes = layer.sizeBytes,
            command = layer.command,
            addedCount = changes.count { it == ChangeType.ADDED },
            modifiedCount = changes.count { it == ChangeType.MODIFIED },
            removedCount = changes.count { it == ChangeType.REMOVED },
            position = position,
            snapshots = snapshots,
        )
    }
    val totalLayerBytes = stats.totalLayerBytes

    val totalImageSize = currentFiles.values.filter { !it.isDir && !it.isSymlink }.sumOf { it.size }
    val wastedBytes = wastedByPath.values.sum()
    val efficiencyPercent = if (totalLayerBytes <= 0L) {
        100.0
    } else {
        ((totalLayerBytes - wastedBytes).coerceAtLeast(0L).toDouble() / totalLayerBytes.toDouble()) * 100.0
    }

    val wastedPaths = wastedByPath.entries
        .map { (path, wasted) ->
            WastedPath(
                path = "/$path",
                count = countByPath[path] ?: 2,
                wastedBytes = wasted,
            )
        }
        .sortedWith(compareByDescending<WastedPath> { it.wastedBytes }.thenBy { it.path })

    return DiveAnalysis(
        imageName = imageName,
        digest = digest,
        architecture = architecture,
        os = os,
        variant = variant,
        totalSizeBytes = totalImageSize,
        totalLayerBytes = totalLayerBytes,
        wastedBytes = wastedBytes,
        efficiencyPercent = efficiencyPercent,
        layers = analyzedLayers,
        wastedPaths = wastedPaths,
    )
}

/**
 * Returns `true` when both this entry and [other] are directories with identical mode, uid and gid,
 * i.e. [other] merely re-lists an existing directory without changing it.
 */
private fun TarFileEntry.isUnchangedDirectory(other: TarFileEntry): Boolean =
    isDir && other.isDir && !isSymlink && !other.isSymlink && mode == other.mode && uid == other.uid && gid == other.gid
