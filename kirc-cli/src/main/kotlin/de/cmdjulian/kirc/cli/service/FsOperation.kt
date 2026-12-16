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

/** Default cap on the bytes `analyze --file` reads over MCP. */
internal const val DEFAULT_MCP_CAT_BYTES: Int = 64 * 1024

/** Default cap on the bytes `kirc analyze --file` writes. */
internal const val DEFAULT_CLI_CAT_BYTES: Int = 256 shl 20

/**
 * Lists the paths of [image] matching [glob] (`**`, `*`, `?`; a path without wildcards lists that directory, or names
 * the file itself). [layer] restricts the listing to one layer, see [selectLayer]; [limit] caps the entries (0: all).
 * [sort] orders them by path or by size (largest first; the largest of all matches, not of the first [limit]).
 */
internal data class FsLsRequest(
    val image: String,
    val glob: String? = null,
    val layer: String? = null,
    val limit: Int = DEFAULT_MAX_FIND_RESULTS,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val sort: FsSort = FsSort.NAME,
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

/** One path of an `analyze -t files` listing; [layer] counts from 1 (the base layer) like `inspect` shows the layers. */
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
)

/** The result of `analyze -t files`. */
@Serializable
internal data class FsLsOutput(
    val image: String,
    val platform: String,
    val glob: String,
    /** The glob after resolving symlinked directories of its literal part, when that changed it. */
    val resolvedGlob: String? = null,
    /** The layer listed (1 is the base layer), `null` for the final filesystem. */
    val layer: Int? = null,
    val entries: List<FsEntryOutput>,
    /** Whether more paths matched than [entries] holds. */
    val truncated: Boolean,
)

/** The result of `analyze --file`: the file's [bytes] (at most the requested cap) and where they came from. */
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
            throw InvalidRequestException("layer $number does not exist: the image has ${layers.size} layers ($range)")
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
internal suspend fun listImageFiles(request: FsLsRequest): FsLsOutput {
    if (request.limit < 0) throw InvalidRequestException("limit must not be negative (0 lists all paths)")
    val limit = if (request.limit == 0) Int.MAX_VALUE else request.limit
    val glob = request.glob?.trim()?.takeIf { it.isNotEmpty() } ?: "/*"
    return openImage(request.image, request.platform, request.access).use { image ->
        val layerIndex = request.layer?.let { selectLayer(image.layers, it) }
        runInterruptibly {
            limitErrors { listFiles(image, glob, layerIndex, limit, request.sort) }
        }
    }
}

private fun listFiles(image: OpenedImage, glob: String, layerIndex: Int?, limit: Int, sort: FsSort): FsLsOutput {
    val layers = layerIndex?.let { listOf(image.layers[it]) } ?: image.layers
    val effective = if (hasWildcard(glob)) glob else directoryGlob(layers, glob, layerIndex != null)
    // the largest paths need all matches; the walk's entry budget bounds them
    val found = findFiles(layers, effective, maxResults = if (sort == FsSort.SIZE) Int.MAX_VALUE else limit)
    val sorted = when (sort) {
        FsSort.NAME -> found.matches.sortedBy { it.path }
        FsSort.SIZE -> found.matches.sortedWith(compareByDescending<FoundFile> { it.size }.thenBy { it.path })
    }
    val entries = sorted.take(limit).map { it.toOutput(layerIndex) }
    return FsLsOutput(
        image = image.name,
        platform = image.platform,
        glob = glob,
        resolvedGlob = found.resolvedGlob ?: effective.takeIf { it != glob },
        layer = layerIndex?.let { it + 1 },
        entries = entries,
        truncated = found.truncated || sorted.size > limit,
    )
}

/** For a path without wildcards: the glob of its children if it is a directory, else the path itself. */
private fun directoryGlob(layers: List<LayerSource>, path: String, singleLayer: Boolean): String {
    val normalized = "/" + normalizeImagePath(path)
    if (normalized == "/") return "/*"
    if (singleLayer) {
        // within one layer a directory may have no entry of its own: its children decide
        return if (findFiles(layers, "$normalized/*", maxResults = 1).matches.isNotEmpty()) "$normalized/*" else normalized
    }
    return when (val resolved = resolveFinalPath(layers, normalized)) {
        is ReadFileResult.IsDirectory -> "$normalized/*"
        is ReadFileResult.NotFound -> throw OperationFailedException("$normalized: ${resolved.reason}")
        else -> normalized
    }
}

private fun hasWildcard(glob: String): Boolean = '*' in glob || '?' in glob

private fun FoundFile.toOutput(layerIndex: Int?): FsEntryOutput =
    FsEntryOutput(path, type, size, mode, linkTarget, (layerIndex ?: this.layerIndex) + 1, layerDigest)

/** Reads the file of [request]. */
internal suspend fun readImageFile(request: FsCatRequest): FsCatResult {
    if (request.maxBytes < 0) throw InvalidRequestException("maxBytes must not be negative")
    if (request.path.isBlank()) throw InvalidRequestException("the path must not be empty")
    return openImage(request.image, request.platform, request.access).use { image ->
        val layerIndex = request.layer?.let { selectLayer(image.layers, it) }
        runInterruptibly {
            val result = limitErrors { readFile(image.layers, request.path, request.maxBytes, layerIndex?.let(LayerSelector::Index)) }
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
            "\nhint: list it with 'kirc analyze -t files ${image.name} ${result.path}' (MCP: analyze with type files)",
    )

    is ReadFileResult.Symlink -> throw OperationFailedException(
        "${result.path} is a symlink to ${result.target} in layer ${result.layerIndex + 1}, which is not followed within one layer" +
            "\nhint: read it without --layer to follow the link through the final filesystem",
    )

    is ReadFileResult.Deleted -> throw OperationFailedException(
        "${result.path} is deleted in layer ${result.layerIndex + 1} by the whiteout ${result.whiteout}",
    )

    is ReadFileResult.NotFound -> throw OperationFailedException("${result.path}: ${result.reason}")
}

/** Reports a walk over the entry budget as a failed operation. */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
private inline fun <T> limitErrors(block: () -> T): T = try {
    block()
} catch (e: ImageFsLimitException) {
    throw OperationFailedException(e.message ?: "the image has too many layer entries")
}

/** The `ls -l` style type and permission string of an `analyze -t files` entry, e.g. `drwxr-xr-x`. */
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

/** One line of an `analyze -t files` listing: mode, size, path and link target. */
internal fun FsEntryOutput.line(sizeWidth: Int = 0): String =
    "${modeString()} ${size.toString().padStart(sizeWidth)} $path" + linkTarget?.let { " -> $it" }.orEmpty()
