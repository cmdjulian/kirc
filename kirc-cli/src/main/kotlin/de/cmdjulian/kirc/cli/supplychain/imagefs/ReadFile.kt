package de.cmdjulian.kirc.cli.supplychain.imagefs

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import kotlin.math.min

/** Default cap on the bytes [readFile] returns. */
internal const val DEFAULT_MAX_READ_BYTES: Int = 1 shl 20

/** Default cap on the symlinks [readFile] follows for one path. */
internal const val MAX_SYMLINK_HOPS: Int = 40

/** Selects one layer of an image: by index (0 is the base layer, -1 the top one) or by digest (full or a unique prefix). */
internal sealed interface LayerSelector {
    /** The layer at [index]; negative indices count from the top (-1 is the top layer). */
    data class Index(val index: Int) : LayerSelector

    /** The layer whose digest is [digest] or starts with it, with or without the `sha256:` algorithm prefix. */
    data class Digest(val digest: String) : LayerSelector

    companion object {
        /** Parses an integer as an [Index] and anything else as a [Digest]. */
        fun parse(value: String): LayerSelector = value.trim().toIntOrNull()?.let(::Index) ?: Digest(value.trim())
    }
}

/**
 * Resolves [selector] to an index into [layers], failing with an [ImageFsException] that names the valid range (or the
 * layer digests) when it selects no layer or, as a digest prefix, more than one.
 */
internal fun resolveLayer(layers: List<LayerSource>, selector: LayerSelector): Int {
    if (layers.isEmpty()) throw ImageFsException("The image has no layers")
    return when (selector) {
        is LayerSelector.Index -> {
            val index = if (selector.index < 0) layers.size + selector.index else selector.index
            if (index !in layers.indices) {
                throw ImageFsException(
                    "Layer ${selector.index} does not exist: the image has ${layers.size} " +
                        "${if (layers.size == 1) "layer" else "layers"} (valid: 0..${layers.size - 1}, or -${layers.size}..-1 from the top)",
                )
            }
            index
        }

        is LayerSelector.Digest -> {
            val wanted = selector.digest.lowercase()
            require(wanted.isNotEmpty()) { "layer digest must not be empty" }
            val matching = layers.indices.filter { i ->
                val digest = layers[i].digest.lowercase()
                digest.startsWith(wanted) || digest.substringAfter(':').startsWith(wanted)
            }
            when (matching.size) {
                1 -> matching.single()

                0 -> throw ImageFsException(
                    "No layer has the digest '${selector.digest}'; the layers are:\n" +
                        layers.withIndex().joinToString("\n") { (i, layer) -> "  $i: ${layer.digest}" },
                )

                else -> throw ImageFsException(
                    "The digest prefix '${selector.digest}' matches ${matching.size} layers (${matching.joinToString()}); use a longer prefix",
                )
            }
        }
    }
}

/** The outcome of [readFile]; [layersOpened] counts the layer streams opened (a hard link opens its layer twice). */
internal sealed interface ReadFileResult {
    /** The requested path, absolute. */
    val path: String
    val layersOpened: Int

    /** The file's content, capped at the requested `maxBytes`. */
    @Suppress("LongParameterList") // the content and where it was found, one property each
    class Found(
        override val path: String,
        /** The absolute path the content was read from, after following symlinks and hard links. */
        val resolvedPath: String,
        val bytes: ByteArray,
        /** The full size of the file. */
        val size: Long,
        /** Whether [bytes] holds less than [size] bytes. */
        val truncated: Boolean,
        /** Whether [bytes] is valid UTF-8 without NUL bytes, so printable as text (otherwise e.g. base64). */
        val isText: Boolean,
        val mode: Int,
        /** The layer that supplied the content. */
        val layerIndex: Int,
        val layerDigest: String,
        override val layersOpened: Int,
    ) : ReadFileResult

    /** The path is a directory, at [resolvedPath] after following symlinks. */
    class IsDirectory(
        override val path: String,
        val resolvedPath: String,
        val layerIndex: Int,
        val layerDigest: String,
        override val layersOpened: Int,
    ) : ReadFileResult

    /** In single-layer mode: the path is a symlink in that layer (not followed, it may point into other layers). */
    class Symlink(
        override val path: String,
        val target: String,
        val layerIndex: Int,
        val layerDigest: String,
        override val layersOpened: Int,
    ) : ReadFileResult

    /** In single-layer mode: the layer deletes the path with the whiteout [whiteout] (of the path or a parent). */
    class Deleted(
        override val path: String,
        val whiteout: String,
        val layerIndex: Int,
        val layerDigest: String,
        override val layersOpened: Int,
    ) : ReadFileResult

    /** The path does not exist (or is not a regular file); [reason] says why. */
    class NotFound(override val path: String, val reason: String, override val layersOpened: Int) : ReadFileResult
}

/**
 * Reads the file at [path] from the image of [layers], returning at most [maxBytes] bytes of it.
 *
 * Without [layer] the final filesystem is read: layers are opened top-down and the walk stops at the first layer that
 * decides the path (has it, deletes it with a whiteout, makes a parent opaque or replaces a parent with a
 * non-directory), so the lower layers, usually the large base layers, are never opened. The reading layer's stream is
 * closed as soon as the file has been read. Symlinks (of the file and of its parent directories, absolute and relative)
 * are followed within the image, at most [maxSymlinkHops] of them.
 *
 * With [layer] only that layer is opened and its stream is closed right after the entry: the result is the file as that
 * layer wrote it, [ReadFileResult.Deleted] when the layer has a whiteout for it, [ReadFileResult.Symlink] for a symlink
 * (not followed), or [ReadFileResult.NotFound] ("not in this layer"). An invalid selection fails with an
 * [ImageFsException].
 */
internal fun readFile(
    layers: List<LayerSource>,
    path: String,
    maxBytes: Int = DEFAULT_MAX_READ_BYTES,
    layer: LayerSelector? = null,
    maxSymlinkHops: Int = MAX_SYMLINK_HOPS,
): ReadFileResult {
    require(maxBytes >= 0) { "maxBytes must not be negative" }
    val requested = "/" + normalizeImagePath(path)
    if (layer != null) return readFromLayer(layers, resolveLayer(layers, layer), requested, maxBytes)
    return FinalFileReader(layers, requested, maxBytes, maxSymlinkHops).read()
}

private fun readFromLayer(layers: List<LayerSource>, index: Int, requested: String, maxBytes: Int): ReadFileResult {
    val target = requested.removePrefix("/")
    val source = layers[index]
    if (target.isEmpty()) return ReadFileResult.IsDirectory(requested, "/", index, source.digest, 0)
    val opened = 1
    var deletedBy: String? = null
    var hardLinkTarget: String? = null
    var result: ReadFileResult? = null
    scanLayer(source) { entry, content ->
        if (entry.kind == EntryKind.WHITEOUT && (entry.target == target || isBelow(target, entry.target!!))) {
            deletedBy = "/" + entry.path
        }
        if (entry.path != target || entry.kind == EntryKind.WHITEOUT) return@scanLayer true
        result = when (entry.kind) {
            EntryKind.FILE -> found(requested, entry, content, maxBytes, index, source.digest, opened)
            EntryKind.DIRECTORY -> ReadFileResult.IsDirectory(requested, requested, index, source.digest, opened)
            EntryKind.SYMLINK -> ReadFileResult.Symlink(requested, entry.target!!, index, source.digest, opened)
            EntryKind.HARDLINK -> null.also { hardLinkTarget = entry.target }
            else -> ReadFileResult.NotFound(requested, "not a regular file (device or FIFO)", opened)
        }
        false
    }
    hardLinkTarget?.let { return readHardLinkTarget(source, index, requested, it, maxBytes, opened + 1) }
    return result
        ?: deletedBy?.let { ReadFileResult.Deleted(requested, it, index, source.digest, opened) }
        ?: ReadFileResult.NotFound(requested, "not in this layer", opened)
}

@Suppress("LongParameterList") // the layer, the link and the read caps
private fun readHardLinkTarget(
    source: LayerSource,
    index: Int,
    requested: String,
    linkTarget: String,
    maxBytes: Int,
    opened: Int,
): ReadFileResult {
    var result: ReadFileResult? = null
    scanLayer(source) { entry, content ->
        if (entry.path == linkTarget && entry.kind == EntryKind.FILE) {
            result = found(requested, entry, content, maxBytes, index, source.digest, opened)
            false
        } else {
            true
        }
    }
    return result ?: ReadFileResult.NotFound(requested, "hard link target /$linkTarget is missing from its layer", opened)
}

@Suppress("LongParameterList") // the entry, its content and where it was found
private fun found(
    requested: String,
    entry: LayerEntry,
    content: InputStream,
    maxBytes: Int,
    index: Int,
    digest: String,
    opened: Int,
): ReadFileResult.Found {
    val wanted = min(entry.size, maxBytes.toLong()).toInt()
    val bytes = content.readNBytes(wanted)
    val truncated = entry.size > bytes.size
    return ReadFileResult.Found(
        path = requested,
        resolvedPath = "/" + entry.path,
        bytes = bytes,
        size = entry.size,
        truncated = truncated,
        isText = isText(bytes, truncated),
        mode = entry.mode,
        layerIndex = index,
        layerDigest = digest,
        layersOpened = opened,
    )
}

/** Whether [bytes] is UTF-8 without NUL bytes; a [truncated] read may end inside a multi-byte character. */
internal fun isText(bytes: ByteArray, truncated: Boolean): Boolean {
    if (bytes.any { it == 0.toByte() }) return false
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val out = CharBuffer.allocate(bytes.size)
    val result = decoder.decode(ByteBuffer.wrap(bytes), out, !truncated)
    return !result.isError && (truncated || !decoder.flush(out).isError)
}

/**
 * Resolves the symlinks of [path] in the final filesystem of [layers] (in any component, see [readFile]) without reading
 * content: a [ReadFileResult.Found] (with no bytes) or [ReadFileResult.IsDirectory] carries the resolved path, a
 * [ReadFileResult.NotFound] the reason.
 */
internal fun resolveFinalPath(layers: List<LayerSource>, path: String): ReadFileResult =
    FinalFileReader(layers, "/" + normalizeImagePath(path), 0, MAX_SYMLINK_HOPS).read()

/** The top-down read of one path of the final filesystem, see [readFile]. */
private class FinalFileReader(
    private val layers: List<LayerSource>,
    private val requested: String,
    private val maxBytes: Int,
    private val maxSymlinkHops: Int,
) {
    private var opened = 0

    fun read(): ReadFileResult {
        var target = requested.removePrefix("/")
        var hops = 0
        while (true) {
            if (target.isEmpty()) {
                return ReadFileResult.IsDirectory(requested, "/", layers.lastIndex, layers.lastOrNull()?.digest.orEmpty(), opened)
            }
            when (val outcome = walk(target)) {
                is Outcome.Decided -> return outcome.result

                is Outcome.Redirect -> {
                    if (++hops > maxSymlinkHops) {
                        return ReadFileResult.NotFound(
                            requested,
                            "too many levels of symbolic links (more than $maxSymlinkHops, a symlink loop?)",
                            opened,
                        )
                    }
                    target = outcome.path
                }
            }
        }
    }

    private sealed interface Outcome {
        class Decided(val result: ReadFileResult) : Outcome

        class Redirect(val path: String) : Outcome
    }

    /** Walks the layers top-down for [target] until one decides it or redirects to a symlink's target. */
    private fun walk(target: String): Outcome {
        // the parents of target that an upper layer has as directories: a lower non-directory there is replaced
        val upperDirs = HashSet<String>()
        for (index in layers.indices.reversed()) {
            opened++
            walkLayer(index, target, upperDirs)?.let { return it }
        }
        return Outcome.Decided(ReadFileResult.NotFound(requested, notFoundReason(target), opened))
    }

    private fun notFoundReason(target: String): String =
        if ("/$target" == requested) "no such file in the image" else "no such file in the image (resolved to /$target)"

    @Suppress("CyclomaticComplexMethod") // one decision per kind of entry that can decide the path
    private fun walkLayer(index: Int, target: String, upperDirs: MutableSet<String>): Outcome? {
        val source = layers[index]
        var deletedBy: String? = null
        var hiddenBelow = false
        var outcome: Outcome? = null
        var hardLinkTarget: String? = null
        val dirsHere = ArrayList<String>()
        scanLayer(source) { entry, content ->
            when {
                entry.kind == EntryKind.WHITEOUT -> {
                    if (entry.target == target || isBelow(target, entry.target!!)) deletedBy = "/" + entry.path
                }

                entry.kind == EntryKind.OPAQUE -> if (isBelow(target, entry.target!!)) hiddenBelow = true

                entry.path == target -> {
                    outcome = when (entry.kind) {
                        EntryKind.FILE -> Outcome.Decided(found(requested, entry, content, maxBytes, index, source.digest, opened))

                        EntryKind.DIRECTORY -> Outcome.Decided(
                            ReadFileResult.IsDirectory(requested, "/" + entry.path, index, source.digest, opened),
                        )

                        EntryKind.SYMLINK -> Outcome.Redirect(resolveLinkTarget(parentOf(entry.path), entry.target!!))

                        EntryKind.HARDLINK -> null.also { hardLinkTarget = entry.target }

                        else -> Outcome.Decided(ReadFileResult.NotFound(requested, "not a regular file (device or FIFO)", opened))
                    }
                    return@scanLayer false
                }

                isBelow(target, entry.path) && entry.path !in upperDirs -> when (entry.kind) {
                    EntryKind.DIRECTORY -> dirsHere += entry.path

                    EntryKind.SYMLINK -> {
                        val rest = target.substring(entry.path.length + 1)
                        outcome = Outcome.Redirect(childOf(resolveLinkTarget(parentOf(entry.path), entry.target!!), rest))
                        return@scanLayer false
                    }

                    else -> {
                        outcome = Outcome.Decided(ReadFileResult.NotFound(requested, "/${entry.path} is not a directory", opened))
                        return@scanLayer false
                    }
                }

                // a parent that an upper layer turned into a directory: this layer's non-directory there hides all below
                isBelow(target, entry.path) && entry.kind != EntryKind.DIRECTORY -> hiddenBelow = true

                // an entry below the target makes it a directory, even without an entry of its own
                isBelow(entry.path, target) -> {
                    outcome = Outcome.Decided(ReadFileResult.IsDirectory(requested, "/$target", index, source.digest, opened))
                    return@scanLayer false
                }
            }
            true
        }
        hardLinkTarget?.let { linkTarget ->
            opened++
            return Outcome.Decided(readHardLinkTarget(source, index, requested, linkTarget, maxBytes, opened))
        }
        outcome?.let { return it }
        deletedBy?.let { whiteout ->
            return Outcome.Decided(ReadFileResult.NotFound(requested, "deleted in layer ${index + 1} by the whiteout $whiteout", opened))
        }
        if (hiddenBelow) return Outcome.Decided(ReadFileResult.NotFound(requested, notFoundReason(target), opened))
        upperDirs += dirsHere
        return null
    }
}
