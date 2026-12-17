package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.imagefs.DEFAULT_MAX_FIND_RESULTS
import de.cmdjulian.kirc.cli.supplychain.imagefs.FoundFile
import de.cmdjulian.kirc.cli.supplychain.imagefs.ImageFsLimitException
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSelector
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import de.cmdjulian.kirc.cli.supplychain.imagefs.ReadFileResult
import de.cmdjulian.kirc.cli.supplychain.imagefs.findFiles
import de.cmdjulian.kirc.cli.supplychain.imagefs.normalizeImagePath
import de.cmdjulian.kirc.cli.supplychain.imagefs.octalMode
import de.cmdjulian.kirc.cli.supplychain.imagefs.readFile
import de.cmdjulian.kirc.cli.supplychain.imagefs.resolveFinalPath
import kotlinx.serialization.Serializable
import java.util.Base64

/** Default cap on the bytes `analyze_file` reads over MCP. */
internal const val DEFAULT_MCP_CAT_BYTES: Int = 64 * 1024

/** Default cap on the bytes `kirc analyze file` writes. */
internal const val DEFAULT_CLI_CAT_BYTES: Int = 256 shl 20

/**
 * Lists the paths of [image] matching [glob] (`**`, `*`, `?`; a path without wildcards lists that directory, or names
 * the file itself). [layer] restricts the listing to one layer, see [selectLayer]. [sort] orders them by path or by
 * size (largest first; the largest of all matches, not of the first [limit]). A directory is listed as a tree, [depth]
 * levels deep (0: all), depth first with the siblings in [sort] order, each directory showing at most [limit] entries
 * (0: all; the rest counted in [FsLsOutput.omitted]) and reporting the bytes of all files below it. A glob lists at
 * most [limit] matches in all.
 */
internal data class FsLsRequest(
    val image: String,
    val glob: String? = null,
    val layer: String? = null,
    val limit: Int = DEFAULT_MAX_FIND_RESULTS,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val sort: FsSort = FsSort.NAME,
    val depth: Int = 1,
)

/** The order of a file listing: by path, or by size with the largest first. */
internal enum class FsSort { NAME, SIZE }

/** Reads the file [path] of [image] (symlinks followed), at most [maxBytes] bytes; [layer] reads it from one layer. */
internal data class FsCatRequest(
    val image: String,
    val path: String,
    val layer: String? = null,
    val maxBytes: Int = DEFAULT_MCP_CAT_BYTES,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
)

/** One path of an `analyze files` listing; [layer] counts from 1 (the base layer) like `inspect` shows the layers. */
@Serializable
internal data class FsEntryOutput(
    val path: String,
    /** `file`, `directory`, `symlink`, `hardlink` or `other`. */
    val type: String,
    val size: Long,
    /** The permission bits in octal, e.g. `0755`. */
    val mode: String,
    val linkTarget: String? = null,
    val layer: Int,
    val layerDigest: String,
    val uid: Long = 0,
    val gid: Long = 0,
)

/** The result of `analyze files`. */
@Serializable
internal data class FsLsOutput(
    val image: String,
    val platform: String,
    val glob: String,
    /** The glob after resolving symlinked directories of its literal part, when that changed it. */
    val resolvedGlob: String? = null,
    /** The layer listed (1 is the base layer), `null` for the final filesystem. */
    val layer: Int? = null,
    /** The directory listed as a tree (entries depth first, a directory's size the total below it); null for a glob. */
    val directory: String? = null,
    val entries: List<FsEntryOutput>,
    /** Whether more paths matched than [entries] holds. */
    val truncated: Boolean,
    /** The paths in all: of the tree down to its depth, or the glob's matches. */
    val total: Int = entries.size,
    /** The bytes of all regular files below the directory (at any depth), or of all files the glob matches. */
    val totalSize: Long = 0,
    /** Per directory of a tree, the entries the per-directory limit left out. */
    val omitted: List<FsOmitted> = emptyList(),
)

/** The [count] entries of [directory] a tree listing left out (the per-directory limit), [size] bytes in all. */
@Serializable
internal data class FsOmitted(val directory: String, val count: Int, val size: Long)

/** The result of `analyze file`: the file's [bytes] (at most the requested cap) and where they came from. */
@Suppress("LongParameterList") // the file's bytes and where they came from, one property each
internal class FsCatResult(
    val image: String,
    val platform: String,
    val path: String,
    val resolvedPath: String,
    val bytes: ByteArray,
    val size: Long,
    val truncated: Boolean,
    val isText: Boolean,
    val mode: String,
    /** The layer that supplied the content, 1 is the base layer. */
    val layer: Int,
    val layerDigest: String,
)

/** [FsCatResult] as JSON: text content as is, binary content base64 encoded ([encoding] says which). */
@Serializable
internal data class FsFileOutput(
    val image: String,
    val platform: String,
    val path: String,
    /** The path the content came from after following symlinks, when it differs from [path]. */
    val resolvedPath: String? = null,
    val size: Long,
    val mode: String,
    val layer: Int,
    val layerDigest: String,
    val truncated: Boolean,
    /** `text` or `base64`. */
    val encoding: String,
    val content: String,
)

/** This file as [FsFileOutput]. */
internal fun FsCatResult.toOutput(): FsFileOutput = FsFileOutput(
    image = image,
    platform = platform,
    path = path,
    resolvedPath = resolvedPath.takeIf { it != path },
    size = size,
    mode = mode,
    layer = layer,
    layerDigest = layerDigest,
    truncated = truncated,
    encoding = if (isText) "text" else "base64",
    content = if (isText) bytes.decodeToString() else Base64.getEncoder().encodeToString(bytes),
)

/**
 * The 0-based index into [layers] of the `--layer` value [raw]: `N` counts from 1 (the base layer, as `inspect` shows
 * them), a negative `-N` from the top (-1 is the top layer); anything else is a layer digest, with or without
 * `sha256:`, or a unique prefix of one.
 */
internal fun selectLayer(layers: List<LayerSource>, raw: String): Int {
    val value = raw.trim()
    if (layers.isEmpty()) throw InvalidRequestException("the image has no layers")
    val range = "1..${layers.size} from the base, or -1..-${layers.size} from the top"
    value.toIntOrNull()?.let { number ->
        val index = when {
            number > 0 -> number - 1
            number < 0 -> layers.size + number
            else -> throw InvalidRequestException("layers count from 1 (the base layer); use $range")
        }
        if (index !in layers.indices) {
            throw InvalidRequestException("layer $number does not exist: the image has ${plural(layers.size, "layer")} ($range)")
        }
        return index
    }
    if (value.isEmpty()) throw InvalidRequestException("--layer must not be empty")
    val wanted = value.lowercase()
    val matching = layers.indices.filter { i ->
        val digest = layers[i].digest.lowercase()
        digest.startsWith(wanted) || digest.substringAfter(':').startsWith(wanted)
    }
    return when (matching.size) {
        1 -> matching.single()

        0 -> throw InvalidRequestException(
            "no layer has the digest '$value'; the layers are:\n" +
                layers.withIndex().joinToString("\n") { (i, layer) -> "  ${i + 1}: ${layer.digest}" },
        )

        else -> throw InvalidRequestException(
            "the digest prefix '$value' matches layers ${matching.joinToString { "${it + 1}" }}; use a longer prefix",
        )
    }
}

/** Lists the paths of the image of [request]. */
internal suspend fun listImageFiles(request: FsLsRequest, progress: OperationProgress = OperationProgress.None): FsLsOutput {
    if (request.limit < 0) throw InvalidRequestException("limit must not be negative (0 lists all paths)")
    val limit = if (request.limit == 0) Int.MAX_VALUE else request.limit
    if (request.depth < 0) throw InvalidRequestException("depth must not be negative (0 lists all levels)")
    val glob = request.glob?.trim()?.takeIf { it.isNotEmpty() } ?: "/"
    progress.step("Resolving ${request.image}")
    return openImage(request.image, request.platform, request.access).use { image ->
        val layerIndex = request.layer?.let { selectLayer(image.layers, it) }
        progress.transfer("Reading")
        runInterruptibly {
            limitErrors { listFiles(image, image.layers(progress), glob, layerIndex, limit, request.sort, request.depth) }
        }
    }
}

@Suppress("LongParameterList") // the listing's options, one parameter each
private fun listFiles(
    image: OpenedImage,
    allLayers: List<LayerSource>,
    glob: String,
    layerIndex: Int?,
    limit: Int,
    sort: FsSort,
    depth: Int,
): FsLsOutput {
    val layers = layerIndex?.let { listOf(allLayers[it]) } ?: allLayers
    val directory = if (hasWildcard(glob)) null else directoryOf(layers, glob, layerIndex != null)
    if (directory != null) return listTree(image, glob, layers, layerIndex, directory, limit, sort, depth)
    // all matches, for the largest paths and the totals; the walk's entry budget bounds them
    val found = findFiles(layers, glob, maxResults = Int.MAX_VALUE)
    val sorted = when (sort) {
        FsSort.NAME -> found.matches.sortedBy { it.path }
        FsSort.SIZE -> found.matches.sortedWith(compareByDescending<FoundFile> { it.size }.thenBy { it.path })
    }
    val entries = sorted.take(limit).map { it.toOutput(layerIndex) }
    return FsLsOutput(
        image = image.name,
        platform = image.platform,
        glob = glob,
        resolvedGlob = found.resolvedGlob,
        layer = layerIndex?.let { it + 1 },
        entries = entries,
        truncated = found.truncated || sorted.size > limit,
        total = sorted.size,
        totalSize = sorted.filter { it.type == "file" }.sumOf { it.size },
    )
}

/**
 * The tree below [directory] ([depth] levels, 0: all), depth first with the siblings in [sort] order; a directory's
 * size is the bytes of all regular files below it, also those deeper than [depth].
 */
@Suppress("LongParameterList") // the listing's options, one parameter each
private fun listTree(
    image: OpenedImage,
    glob: String,
    layers: List<LayerSource>,
    layerIndex: Int?,
    directory: String,
    limit: Int,
    sort: FsSort,
    depth: Int,
): FsLsOutput {
    val effective = if (directory == "/") "/**" else "$directory/**"
    val found = findFiles(layers, effective, maxResults = Int.MAX_VALUE)
    val below = found.matches.filter { it.path != directory && isUnder(it.path, directory) }
    val totals = HashMap<String, Long>()
    for (file in below) {
        if (file.type != "file") continue
        var parent = file.path.substringBeforeLast('/')
        while (parent.length > directory.trimEnd('/').length) {
            totals.merge(parent, file.size, Long::plus)
            parent = parent.substringBeforeLast('/')
        }
    }
    val sized = below.map { if (it.type == "directory") it.copy(size = totals[it.path] ?: 0L) else it }
    val shown = if (depth == 0) sized else sized.filter { levelBelow(it.path, directory) <= depth }
    val omitted = ArrayList<FsOmitted>()
    val ordered = depthFirst(shown, directory, sort, limit, omitted)
    return FsLsOutput(
        image = image.name,
        platform = image.platform,
        glob = glob,
        resolvedGlob = found.resolvedGlob,
        layer = layerIndex?.let { it + 1 },
        directory = directory,
        entries = ordered.map { it.toOutput(layerIndex) },
        truncated = omitted.isNotEmpty(),
        total = shown.size,
        totalSize = below.filter { it.type == "file" }.sumOf { it.size },
        omitted = omitted,
    )
}

/** Whether [path] is [root] or below it (`/` holds every path). */
private fun isUnder(path: String, root: String): Boolean = root == "/" || path == root || path.startsWith("$root/")

/** How many levels [path] is below [root]: 1 for a child. */
private fun levelBelow(path: String, root: String): Int = path.removePrefix(root.trimEnd('/')).count { it == '/' }

/**
 * [entries] depth first from [root], the children of each directory in [sort] order, at most [limit] of them; the
 * directories with more children get an [FsOmitted] in [omitted] (and their left-out children are not descended into).
 */
private fun depthFirst(entries: List<FoundFile>, root: String, sort: FsSort, limit: Int, omitted: MutableList<FsOmitted>): List<FoundFile> {
    val order = when (sort) {
        FsSort.NAME -> compareBy<FoundFile> { it.path }
        FsSort.SIZE -> compareByDescending<FoundFile> { it.size }.thenBy { it.path }
    }
    val children = entries.groupBy { it.path.substringBeforeLast('/').ifEmpty { "/" } }
    fun listed(directory: String): List<FoundFile> {
        val all = children[directory].orEmpty().sortedWith(order)
        if (all.size > limit) {
            val rest = all.drop(limit)
            omitted += FsOmitted(directory, rest.size, rest.filter { it.type == "file" || it.type == "directory" }.sumOf { it.size })
        }
        return all.take(limit)
    }
    val result = ArrayList<FoundFile>(entries.size)
    val stack = ArrayDeque<FoundFile>()
    listed(root.trimEnd('/').ifEmpty { "/" }).asReversed().forEach(stack::addLast)
    while (stack.isNotEmpty()) {
        val entry = stack.removeLast()
        result += entry
        listed(entry.path).asReversed().forEach(stack::addLast)
    }
    return result
}

/**
 * For a path without wildcards: the normalized directory it names (`/` for the root), or null when it names a file.
 * Within one layer a directory may have no entry of its own: its children decide.
 */
private fun directoryOf(layers: List<LayerSource>, path: String, singleLayer: Boolean): String? {
    val normalized = "/" + normalizeImagePath(path)
    if (normalized == "/") return normalized
    if (singleLayer) return normalized.takeIf { findFiles(layers, "$normalized/*", maxResults = 1).matches.isNotEmpty() }
    return when (val resolved = resolveFinalPath(layers, normalized)) {
        is ReadFileResult.IsDirectory -> normalized
        is ReadFileResult.NotFound -> throw ImagePathNotFoundException("$normalized: ${resolved.reason}")
        else -> null
    }
}

private fun hasWildcard(glob: String): Boolean = '*' in glob || '?' in glob

private fun FoundFile.toOutput(layerIndex: Int?): FsEntryOutput =
    FsEntryOutput(path, type, size, mode, linkTarget, (layerIndex ?: this.layerIndex) + 1, layerDigest, uid, gid)

/** Reads the file of [request]. */
internal suspend fun readImageFile(request: FsCatRequest, progress: OperationProgress = OperationProgress.None): FsCatResult {
    if (request.maxBytes < 0) throw InvalidRequestException("maxBytes must not be negative")
    if (request.path.isBlank()) throw InvalidRequestException("the path must not be empty")
    progress.step("Resolving ${request.image}")
    return openImage(request.image, request.platform, request.access).use { image ->
        val layerIndex = request.layer?.let { selectLayer(image.layers, it) }
        progress.transfer("Reading")
        runInterruptibly {
            val result =
                limitErrors { readFile(image.layers(progress), request.path, request.maxBytes, layerIndex?.let(LayerSelector::Index)) }
            catResult(image, result)
        }
    }
}

private fun catResult(image: OpenedImage, result: ReadFileResult): FsCatResult = when (result) {
    is ReadFileResult.Found -> FsCatResult(
        image = image.name,
        platform = image.platform,
        path = result.path,
        resolvedPath = result.resolvedPath,
        bytes = result.bytes,
        size = result.size,
        truncated = result.truncated,
        isText = result.isText,
        mode = octalMode(result.mode),
        layer = result.layerIndex + 1,
        layerDigest = result.layerDigest,
    )

    is ReadFileResult.IsDirectory -> throw OperationFailedException(
        "${result.path} is a directory" + (if (result.resolvedPath != result.path) " (${result.resolvedPath})" else "") +
            "\nhint: list it with 'kirc analyze files ${image.name} ${result.path}' (MCP: analyze_files)",
    )

    is ReadFileResult.Symlink -> throw OperationFailedException(
        "${result.path} is a symlink to ${result.target} in layer ${result.layerIndex + 1}, which is not followed within one layer" +
            "\nhint: read it without --layer to follow the link through the final filesystem",
    )

    is ReadFileResult.Deleted -> throw OperationFailedException(
        "${result.path} is deleted in layer ${result.layerIndex + 1} by the whiteout ${result.whiteout}",
    )

    is ReadFileResult.NotFound -> throw ImagePathNotFoundException("${result.path}: ${result.reason}")
}

/** Reports a walk over the entry budget as a failed operation. */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
private inline fun <T> limitErrors(block: () -> T): T = try {
    block()
} catch (e: ImageFsLimitException) {
    throw OperationFailedException(e.message ?: "the image has too many layer entries")
}

/** The `ls -l` style type and permission string of an `analyze files` entry, e.g. `drwxr-xr-x`. */
internal fun FsEntryOutput.modeString(): String {
    val typeChar = when (type) {
        "directory" -> 'd'
        "symlink" -> 'l'
        "hardlink" -> 'h'
        "other" -> 'c'
        else -> '-'
    }
    val bits = mode.toIntOrNull(8) ?: 0
    val perms = StringBuilder()
    for (shift in intArrayOf(6, 3, 0)) {
        val triple = bits shr shift and 0b111
        perms.append(if (triple and 0b100 != 0) 'r' else '-')
        perms.append(if (triple and 0b010 != 0) 'w' else '-')
        perms.append(if (triple and 0b001 != 0) 'x' else '-')
    }
    return "$typeChar$perms"
}

/** The `uid:gid` owner of an `analyze files` entry. */
internal fun FsEntryOutput.owner(): String = "$uid:$gid"

/** One line of an `analyze files` listing: mode, owner, size, path and link target. */
internal fun FsEntryOutput.line(sizeWidth: Int = 0, ownerWidth: Int = 0): String =
    "${modeString()} ${owner().padEnd(ownerWidth)} ${size.toString().padStart(sizeWidth)} $path" + linkTarget?.let { " -> $it" }.orEmpty()
