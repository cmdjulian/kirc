package de.cmdjulian.kirc.cli.supplychain.imagefs

import kotlinx.serialization.Serializable

/** A path of the final filesystem matched by [findFiles]. */
@Serializable
internal data class FoundFile(
    /** The absolute image path, e.g. `/usr/lib/libssl.so.3`. */
    val path: String,
    /** `file`, `directory`, `symlink`, `hardlink` or `other` (device, FIFO). */
    val type: String,
    /** The content size of a regular file in bytes (0 for other types; a hard link reports its target's size). */
    val size: Long,
    /** The permission bits in octal, e.g. `0755`. */
    val mode: String,
    /** The target of a symlink (as stored) or the absolute image path of a hard link's target. */
    val linkTarget: String? = null,
    /** The index of the layer that last wrote the path (0 is the base layer). */
    val layerIndex: Int,
    val layerDigest: String,
    /** The numeric owner and group of the entry (0 for a directory without a tar entry of its own). */
    val uid: Long = 0,
    val gid: Long = 0,
)

/** The result of [findFiles]. */
@Serializable
internal data class FindFilesResult(
    val glob: String,
    /**
     * The glob actually matched when the directories of its leading literal part go through symlinks (e.g.
     * `/usr/lib/jvm/java-21-openjdk/lib/` + `*` for `/usr/lib/jvm/default-jvm/lib/` + `*`); the matches are reported
     * under the requested directories. Null when nothing was resolved.
     */
    val resolvedGlob: String? = null,
    /**
     * The matches, sorted by path, at most `maxResults` of them. When `truncated`, these are the first matches the
     * top-down walk found, not the first paths in sort order.
     */
    val matches: List<FoundFile>,
    /** Whether more paths matched than were returned. */
    val truncated: Boolean,
    /** How many layers were read, from the top. */
    val layersScanned: Int,
    val layersTotal: Int,
    /** Whether `maxLayers` stopped the walk before the base layer, so paths only in lower layers are missing. */
    val incomplete: Boolean,
)

/** Default cap on the matches [findFiles] returns. */
internal const val DEFAULT_MAX_FIND_RESULTS = 1000

/**
 * Finds the paths of the final filesystem of [layers] (whiteouts and opaque directories applied) that match [glob], see
 * [Glob]. Layers are read top-down; the walk stops as soon as more than [maxResults] paths matched (`truncated`), and
 * after the top [maxLayers] layers (`incomplete`). The directories of the glob's leading literal part are resolved
 * through symlinks first (so `/usr/lib/jvm/default-jvm/lib/` + `*` lists the JDK the link points to), matches are
 * reported under the requested path; symlinks and hard links that match are reported with their targets and not
 * followed. Fails with [ImageFsLimitException] after [maxEntries] tar entries.
 */
internal fun findFiles(
    layers: List<LayerSource>,
    glob: String,
    maxResults: Int = DEFAULT_MAX_FIND_RESULTS,
    maxLayers: Int = Int.MAX_VALUE,
    maxEntries: Long = DEFAULT_MAX_WALK_ENTRIES,
): FindFilesResult {
    require(maxResults >= 1) { "maxResults must be at least 1" }
    require(maxLayers >= 1) { "maxLayers must be at least 1" }
    val literal = Glob.literalPrefix(glob)
    val resolvedPrefix = literal?.let { resolvedDirectory(layers, it) }?.takeIf { it != literal }
    val effectiveGlob = if (resolvedPrefix !=
        null
    ) {
        "/" + childOf(resolvedPrefix, glob.trimStart('/').substring(literal.length).trimStart('/'))
    } else {
        glob
    }
    val matcher = Glob(effectiveGlob)
    val mask = OverlayMask()
    val matches = HashMap<String, FoundFile>()
    // the parent directories already visited, so each implicit directory is checked once
    val seenDirs = HashSet<String>()
    var truncated = false
    var scanned = 0
    var seen = 0L
    for (index in layers.indices.reversed()) {
        if (truncated || scanned >= maxLayers) break
        scanned++
        val layer = layers[index]
        val changes = LayerChanges()
        // the sizes of this layer's files, for hard links to them (a link's target is always earlier in the same tar)
        val fileSizes = HashMap<String, Long>()
        scanLayer(layer) { entry, _ ->
            if (++seen > maxEntries) throw ImageFsLimitException("Image has more than $maxEntries layer entries")
            if (entry.kind == EntryKind.FILE) fileSizes[entry.path] = entry.size
            if (entry.kind == EntryKind.WHITEOUT || entry.kind == EntryKind.OPAQUE || mask.hides(entry.path)) {
                if (entry.kind == EntryKind.WHITEOUT || entry.kind == EntryKind.OPAQUE) changes.record(entry)
                return@scanLayer true
            }
            changes.record(entry)
            // a directory that only exists through the entries below it (no tar entry of its own) is listed too
            for (dir in implicitDirectories(entry.path, seenDirs)) {
                if (!matcher.matches(dir) || mask.hides(dir)) continue
                val shown = shownPath(dir, literal, resolvedPrefix)
                if (shown !in matches) matches[shown] = implicitDirectory(shown, index, layer.digest)
            }
            if (matcher.matches(entry.path)) {
                val shown = shownPath(entry.path, literal, resolvedPrefix)
                matches[shown] = foundFile(entry, shown, index, layer.digest, fileSizes)
            }
            if (matches.size > maxResults) {
                truncated = true
                return@scanLayer false
            }
            true
        }
        mask.commit(changes)
    }
    val sorted = matches.values.sortedBy { it.path }.take(maxResults)
    return FindFilesResult(
        glob = glob,
        resolvedGlob = effectiveGlob.takeIf { resolvedPrefix != null },
        matches = sorted,
        truncated = truncated,
        layersScanned = scanned,
        layersTotal = layers.size,
        incomplete = !truncated && scanned < layers.size,
    )
}

/** The path a match at [path] is reported under: below the requested [literal] directory when it was resolved through symlinks. */
private fun shownPath(path: String, literal: String?, resolvedPrefix: String?): String = if (literal != null && resolvedPrefix != null &&
    isBelow(path, resolvedPrefix)
) {
    literal + path.substring(resolvedPrefix.length)
} else {
    path
}

/** The parent directories of [path] not yet in [seen] (which records them), nearest first. */
private fun implicitDirectories(path: String, seen: MutableSet<String>): List<String> {
    val dirs = ArrayList<String>()
    var dir = parentOf(path)
    while (dir.isNotEmpty() && seen.add(dir)) {
        dirs += dir
        dir = parentOf(dir)
    }
    return dirs
}

private const val IMPLICIT_DIR_MODE = 0b111_101_101

/** A directory without a tar entry of its own, as tar extraction creates it (mode 0755). */
private fun implicitDirectory(shownPath: String, index: Int, digest: String): FoundFile =
    FoundFile("/$shownPath", "directory", 0, octalMode(IMPLICIT_DIR_MODE), null, index, digest)

/** The directory [path] leads to after following symlinks, or null when it is no directory of the final filesystem. */
private fun resolvedDirectory(layers: List<LayerSource>, path: String): String? =
    (resolveFinalPath(layers, path) as? ReadFileResult.IsDirectory)?.resolvedPath?.removePrefix("/")

private fun foundFile(entry: LayerEntry, shownPath: String, index: Int, digest: String, fileSizes: Map<String, Long>): FoundFile {
    val type = when (entry.kind) {
        EntryKind.FILE -> "file"
        EntryKind.DIRECTORY -> "directory"
        EntryKind.SYMLINK -> "symlink"
        EntryKind.HARDLINK -> "hardlink"
        else -> "other"
    }
    val size = if (entry.kind == EntryKind.HARDLINK) fileSizes[entry.target] ?: 0L else entry.size
    val linkTarget = when (entry.kind) {
        EntryKind.SYMLINK -> entry.target
        EntryKind.HARDLINK -> entry.target?.let { "/$it" }
        else -> null
    }
    return FoundFile("/$shownPath", type, size, octalMode(entry.mode), linkTarget, index, digest, entry.uid, entry.gid)
}

/**
 * A path glob over normalized image paths: `**` matches any number of whole path components (also none), `*` any run
 * of characters within one component, `?` one character other than `/`; everything else matches literally. A leading
 * `/` is optional (`/etc/os-rel*` and `etc/os-rel*` are the same glob). A glob without any `/` matches the last
 * component of a path anywhere in the image, like `find -name` (`libssl*` is the same as `**` + `/libssl*`), while
 * `/libssl*` only matches at the root.
 */
internal class Glob(glob: String) {
    private val regex: Regex

    init {
        require(glob.isNotBlank()) { "glob must not be empty" }
        val trimmed = glob.trimStart('/')
        val effective = if ('/' in glob || trimmed == "**") trimmed else "**/$trimmed"
        regex = Regex(toRegex(effective))
    }

    /** Whether the normalized [path] (no leading slash) matches. */
    fun matches(path: String): Boolean = regex.matches(path)

    companion object {
        /**
         * The directories of [glob] before its first component with a wildcard, normalized (`usr/lib` for `/usr/lib/` +
         * `*`), or null when the glob starts with a wildcard or has no `/`.
         */
        fun literalPrefix(glob: String): String? {
            if ('/' !in glob) return null
            val components = glob.trimStart('/').split('/')
            val literal = components.dropLast(1).takeWhile { '*' !in it && '?' !in it }
            return literal.filter { it.isNotEmpty() }.joinToString("/").takeIf { it.isNotEmpty() }
        }
    }

    private fun toRegex(glob: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < glob.length) {
            val c = glob[i]
            when {
                glob.startsWith("**/", i) -> {
                    out.append("(?:.*/)?")
                    i += 3
                    continue
                }

                glob.startsWith("/**", i) && i + 3 == glob.length -> {
                    out.append("(?:/.*)?")
                    i += 3
                    continue
                }

                glob.startsWith("**", i) -> {
                    out.append(".*")
                    i += 2
                    continue
                }

                c == '*' -> out.append("[^/]*")

                c == '?' -> out.append("[^/]")

                else -> out.append(Regex.escape(c.toString()))
            }
            i++
        }
        return out.toString()
    }
}
