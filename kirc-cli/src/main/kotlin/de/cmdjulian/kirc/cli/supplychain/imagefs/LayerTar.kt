package de.cmdjulian.kirc.cli.supplychain.imagefs

import de.cmdjulian.kirc.cli.BoundedTarInputStream
import de.cmdjulian.kirc.cli.DiveLimits
import de.cmdjulian.kirc.cli.normalizeTarPath
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream

/**
 * One layer of an image, ordered by the caller (index 0 is the base layer).
 *
 * [open] returns the layer as a decompressed tar stream (see `decompressLayerStream`); each call starts a new read, so a
 * layer may be opened more than once (a hard link's target is read in a second pass). The stream is closed by the reader,
 * often before its end: closing it early is what aborts the rest of a download.
 */
internal class LayerSource(val digest: String, val open: () -> InputStream)

/** Raised for invalid requests to the image filesystem, such as an unknown layer selection. */
internal class ImageFsException(message: String) : IllegalArgumentException(message)

/** The kind of a tar entry of a layer, with the OCI whiteouts split out. */
internal enum class EntryKind {
    FILE,
    DIRECTORY,
    SYMLINK,
    HARDLINK,

    /** A device or a FIFO. */
    OTHER,

    /** A `.wh.<name>` file: [LayerEntry.target] is the removed path. */
    WHITEOUT,

    /** A `.wh..wh..opq` file: [LayerEntry.target] is the directory whose lower contents are hidden ("" for the root). */
    OPAQUE,
}

/**
 * A normalized tar entry: [path] is relative to the image root without a leading slash, [target] is the normalized
 * removed path of a whiteout or opaque marker, the image path of a hard link's target, or the raw target of a symlink.
 */
@Suppress("LongParameterList") // one property per tar header field kirc reads
internal class LayerEntry(
    val path: String,
    val kind: EntryKind,
    val size: Long,
    val mode: Int,
    val target: String?,
    val uid: Long = 0,
    val gid: Long = 0,
)

/** Default cap on the entries visited across all layers of one walk. */
internal const val DEFAULT_MAX_WALK_ENTRIES: Long = 5_000_000L

private const val OPAQUE_MARKER = ".wh..wh..opq"
private const val WHITEOUT_PREFIX = ".wh."
private const val TAR_BUFFER = 64 * 1024
private const val DEFAULT_DIR_MODE = 0b111_101_101
private const val DEFAULT_FILE_MODE = 0b110_100_100

/**
 * Streams the entries of [layer] to [visit] together with a stream of the entry's content (closing it is a no-op).
 * [visit] returns false to stop early; the layer stream is closed either way. Entries are never buffered.
 */
internal fun scanLayer(layer: LayerSource, visit: (LayerEntry, InputStream) -> Boolean) {
    layer.open().use { raw ->
        val tar = BoundedTarInputStream(BufferedInputStream(raw, TAR_BUFFER), DiveLimits.DEFAULT_MAX_PATH_LENGTH)
        val content = object : FilterInputStream(tar) {
            override fun close() = Unit
        }
        while (true) {
            val entry = tar.nextEntry ?: break
            val view = toLayerEntry(entry) ?: continue
            if (!visit(view, content)) break
        }
    }
}

private fun toLayerEntry(entry: TarArchiveEntry): LayerEntry? {
    val path = normalizeTarPath(entry.name) ?: return null
    val name = path.substringAfterLast('/')
    val parent = parentOf(path)
    if (name == OPAQUE_MARKER) return LayerEntry(path, EntryKind.OPAQUE, 0, 0, parent)
    if (name.startsWith(WHITEOUT_PREFIX)) {
        val removed = name.removePrefix(WHITEOUT_PREFIX)
        // a bare ".wh." names nothing; it must not remove the directory it is in
        if (removed.isEmpty()) return null
        return LayerEntry(path, EntryKind.WHITEOUT, 0, 0, childOf(parent, removed))
    }
    val kind = when {
        entry.isDirectory -> EntryKind.DIRECTORY
        entry.isSymbolicLink -> EntryKind.SYMLINK
        entry.isLink -> EntryKind.HARDLINK
        entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> EntryKind.OTHER
        else -> EntryKind.FILE
    }
    val target = when (kind) {
        EntryKind.SYMLINK -> entry.linkName
        EntryKind.HARDLINK -> normalizeTarPath(entry.linkName)
        else -> null
    }
    val size = if (kind == EntryKind.FILE) entry.size.coerceAtLeast(0L) else 0L
    val defaultMode = if (kind == EntryKind.DIRECTORY) DEFAULT_DIR_MODE else DEFAULT_FILE_MODE
    val mode = if (entry.mode != 0) entry.mode and 0b111_111_111_111 else defaultMode
    return LayerEntry(path, kind, size, mode, target, entry.longUserId, entry.longGroupId)
}

/** The parent of a normalized [path], "" for a top-level entry. */
internal fun parentOf(path: String): String = path.substringBeforeLast('/', "")

/** The normalized path of [name] in directory [dir] ("" is the root). */
internal fun childOf(dir: String, name: String): String = if (dir.isEmpty()) name else "$dir/$name"

/** Whether [path] lies strictly below directory [dir] ("" is the root, below which everything lies). */
internal fun isBelow(path: String, dir: String): Boolean =
    dir.isEmpty() || (path.length > dir.length && path.startsWith(dir) && path[dir.length] == '/')

/**
 * Resolves a symlink [target] found in directory [linkDir] to a normalized image path: an absolute target starts at the
 * image root, `..` never climbs above the root (as in a chroot), so a link can never point out of the image.
 */
internal fun resolveLinkTarget(linkDir: String, target: String): String {
    val parts = ArrayList<String>()
    if (!target.startsWith("/")) parts += linkDir.split('/').filter { it.isNotEmpty() }
    for (part in target.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
            else -> parts += part
        }
    }
    return parts.joinToString("/")
}

/** Normalizes a user-supplied image path ("/etc/os-release", "etc/./os-release") to the form tar entries use. */
internal fun normalizeImagePath(path: String): String = resolveLinkTarget("", path)

/** Formats the permission bits of [mode] as four octal digits, e.g. `0755`. */
internal fun octalMode(mode: Int): String = "0" + (mode and 0b111_111_111_111).toString(8).padStart(3, '0')

/**
 * The paths decided by the layers above the one being read (walking top-down): a lower entry is hidden when an upper
 * layer has an entry at the same path, removed it or one of its parents with a whiteout, made a parent opaque, or put a
 * non-directory at one of its parents. Changes of a layer apply to the layers below it only, so they are collected in a
 * [LayerChanges] and committed once the layer has been read.
 */
internal class OverlayMask {
    private val present = HashMap<String, Boolean>()
    private val removed = HashSet<String>()
    private val opaque = HashSet<String>()

    /** Whether an upper layer already decided [path], so a lower layer's entry for it is not in the final filesystem. */
    fun hides(path: String): Boolean {
        if (path in present || path in removed) return true
        var ancestor = path
        while (ancestor.isNotEmpty()) {
            ancestor = parentOf(ancestor)
            if (ancestor in removed || ancestor in opaque || present[ancestor] == false) return true
        }
        return false
    }

    /** Applies the changes of a fully read layer. */
    fun commit(changes: LayerChanges) {
        for ((path, isDir) in changes.present) present.putIfAbsent(path, isDir)
        removed += changes.removed
        opaque += changes.opaque
    }
}

/** The visible entries, whiteouts and opaque markers of one layer, committed to an [OverlayMask] after the layer. */
internal class LayerChanges {
    internal val present = HashMap<String, Boolean>()
    internal val removed = HashSet<String>()
    internal val opaque = HashSet<String>()

    /** Records [entry] (a visible one, a whiteout or an opaque marker). */
    fun record(entry: LayerEntry) {
        when (entry.kind) {
            EntryKind.WHITEOUT -> removed += entry.target!!
            EntryKind.OPAQUE -> opaque += entry.target!!
            else -> present[entry.path] = entry.kind == EntryKind.DIRECTORY
        }
    }
}
