package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Healthcheck
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.SortedMap
import kotlin.math.abs

/** The result of `kirc diff`: the [report] (what `--json` prints) and the merged file tree (for a narrowed files diff). */
internal class ImageDiff(val report: DiffReport, val fileTree: DiffNode?)

/**
 * Everything `kirc diff` found. A section is `null` when its type was not requested; [packages] and [files] are also
 * `null` when the images are [identical] (same manifest digest), as no layer is read then.
 */
@Serializable
internal data class DiffReport(
    val imageA: DiffImageInfo,
    val imageB: DiffImageInfo,
    val identical: Boolean,
    val types: List<String>,
    val size: SizeDiff? = null,
    val metadata: List<MetadataChange>? = null,
    val history: HistoryDiff? = null,
    val layers: LayersDiff? = null,
    val packages: PackagesDiff? = null,
    val files: FilesDiff? = null,
    /** The unified diffs of the files `-t file=PATH` asked for, in that order; `null` for none or identical images. */
    val fileDiffs: List<FileDiff>? = null,
)

/**
 * The sizes of both images: compressed (the layer blobs) and uncompressed, the sum of the uncompressed layer tars (what
 * is unpacked, not the final filesystem, see [FilesDiff.sizeA] for that). The uncompressed sizes are counted exactly
 * ([uncompressedExact]) when the diff read every layer anyway (`packages`, `files`), else estimated from a few bytes of
 * each layer blob (gzip ISIZE, zstd frame size). A layer whose size cannot be told (no such header: eStargz,
 * zstd:chunked; a failed range request) is left out: [unknownLayersA] and [unknownLayersB] count those, [unknownReason]
 * says why, and the uncompressed size is then the sum of the other layers, `null` when no layer's size is known.
 */
@Serializable
internal data class SizeDiff(
    val compressedA: Long,
    val compressedB: Long,
    val uncompressedA: Long? = null,
    val uncompressedB: Long? = null,
    val uncompressedExact: Boolean = false,
    val unknownLayersA: Int = 0,
    val unknownLayersB: Int = 0,
    val unknownReason: String? = null,
)

/**
 * One file compared (`diff -t file=PATH`): [change] tells whether only B ([FileChange.ADDED]) or A has it, or whether its
 * content differs. [a] and [b] describe it per image, [missingA] and [missingB] say why an image has no such file.
 * [diff] holds the unified diff hunks of a text file; a [binary] file (NUL bytes or not UTF-8) or one [tooLarge] to
 * compare line by line is compared by size and SHA-256 only.
 */
@Serializable
internal data class FileDiff(
    val path: String,
    val change: FileChange,
    val a: FileVersion? = null,
    val b: FileVersion? = null,
    val missingA: String? = null,
    val missingB: String? = null,
    val binary: Boolean = false,
    val tooLarge: Boolean = false,
    val diff: List<String>? = null,
)

/** A file in one image: its size, the SHA-256 of its content, the layer (1 = base) and the path it resolved to via links. */
@Serializable
internal data class FileVersion(val size: Long, val sha256: String? = null, val layer: Int, val resolvedPath: String? = null)

/** One side of a diff: its name as given, the digest of the platform's manifest, platform and compressed size. */
@Serializable
internal data class DiffImageInfo(
    val name: String,
    val digest: String,
    val platform: String,
    val layers: Int,
    val compressedSizeBytes: Long,
    val created: String? = null,
)

/** A config field that differs: [field] (`user`, `env.PATH`, `labels.version`, ...), its value in A and in B (`null`: not set). */
@Serializable
internal data class MetadataChange(val field: String, val a: String? = null, val b: String? = null)

/**
 * The layers at one position ([index], 1 = base) of both images side by side: digest, compressed size and build
 * command of A's and B's layer. [change] is unchanged for the same digest, modified for different ones, removed when
 * only A has a layer there and added when only B has one.
 */
@Serializable
internal data class LayerDiffRow(
    val index: Int,
    val change: FileChange,
    val digestA: String? = null,
    val sizeA: Long? = null,
    val commandA: String? = null,
    val digestB: String? = null,
    val sizeB: Long? = null,
    val commandB: String? = null,
)

/**
 * The layers compared: compressed sizes of A and B, the layers both have (by digest, at any position) and those only
 * one has, and the layers side by side by position.
 */
@Serializable
internal data class LayersDiff(
    val sizeA: Long,
    val sizeB: Long,
    val delta: Long,
    val shared: Int,
    val sharedBytes: Long,
    val onlyA: Int,
    val onlyB: Int,
    val rows: List<LayerDiffRow>,
)

/** How a history step or a file differs between the images. */
@Serializable
internal enum class FileChange {
    @SerialName("unchanged")
    UNCHANGED,

    @SerialName("added")
    ADDED,

    @SerialName("removed")
    REMOVED,

    @SerialName("modified")
    MODIFIED,
}

/** A build step in the unified history: in both images ([FileChange.UNCHANGED]), only in A (removed) or only in B (added). */
@Serializable
internal data class HistoryLine(
    val change: FileChange,
    val indexA: Int? = null,
    val indexB: Int? = null,
    val command: String,
    val emptyLayer: Boolean = false,
)

/** The build histories compared step by step (by command, not by time): counts and the unified steps. */
@Serializable
internal data class HistoryDiff(val stepsA: Int, val stepsB: Int, val added: Int, val removed: Int, val steps: List<HistoryLine>)

/**
 * The final filesystems compared. Counts are per path, [entries] roll up an added or removed directory into one entry.
 * Sizes are uncompressed bytes of regular files. A file is modified when its type, size, content (SHA-256), mode,
 * owner or link target differ; [mtimeOnly] counts files that differ in their modification time only (not modified).
 */
@Serializable
internal data class FilesDiff(
    val sizeA: Long,
    val sizeB: Long,
    val delta: Long,
    val added: Int,
    val removed: Int,
    val modified: Int,
    val mtimeOnly: Int,
    val addedBytes: Long,
    val removedBytes: Long,
    val entries: List<FileDiffEntry>,
)

/**
 * A path that was added, removed or modified. A directory ends with `/`; an added or removed one stands for its whole
 * subtree, [entries] paths. [changed] names the attributes of a modified path that differ: `type`, `size`, `mode`,
 * `owner`, `link`, and `children` for a directory standing for the changes below it (`--depth`, the MCP tool's
 * `depth`), [entries] being their number then. [owner] is the `uid:gid` of the path (B's, else A's).
 */
@Serializable
internal data class FileDiffEntry(
    val path: String,
    val change: FileChange,
    val type: String,
    val sizeA: Long? = null,
    val sizeB: Long? = null,
    val delta: Long,
    val entries: Int? = null,
    val changed: List<String> = emptyList(),
    val modeA: String? = null,
    val modeB: String? = null,
    val ownerA: String? = null,
    val ownerB: String? = null,
    val linkA: String? = null,
    val linkB: String? = null,
    val owner: String? = null,
)

/**
 * A path of the merged file tree of both images: its entry in A ([a]) and B ([b]), `null` for a directory that only
 * exists as the parent of other entries or not at all; [inA] and [inB] tell whether the path exists in the image.
 * Directory sizes and changes roll up from their children ([rollUp]).
 */
internal class DiffNode(val name: String, val path: String) {
    var a: TarFileEntry? = null
    var b: TarFileEntry? = null
    var inA: Boolean = false
    var inB: Boolean = false
    var sizeA: Long = 0L
    var sizeB: Long = 0L
    var change: FileChange = FileChange.UNCHANGED

    /** The attributes of this path itself that differ (`type`, `size`, `mode`, `owner`, `link`); empty for a rolled up change. */
    var changed: List<String> = emptyList()

    /** Whether only the modification time of this file differs. */
    var mtimeOnly: Boolean = false

    /** The number of paths in this subtree, this one included. */
    var count: Int = 1
    val children: MutableMap<String, DiffNode> = LinkedHashMap()

    val isDir: Boolean get() = children.isNotEmpty() || ((b ?: a)?.isDir ?: true)
    val delta: Long get() = sizeB - sizeA

    /** The entry shown for this path: B's, else A's. */
    val entry: TarFileEntry? get() = b ?: a
}

/** The display type of [entry]: `dir`, `symlink` or `file`. */
internal fun entryType(entry: TarFileEntry?): String = when {
    entry == null || entry.isDir -> "dir"
    entry.isSymlink -> "symlink"
    else -> "file"
}

private const val PERMISSION_BITS = 0b111_111_111_111

/** The attributes in which [a] and [b] differ: `type`, `size`, `content` (same size), `mode`, `owner`, `link`. */
internal fun changedAttributes(a: TarFileEntry, b: TarFileEntry): List<String> = buildList {
    if (entryType(a) != entryType(b)) add("type")
    if (!a.isDir && !b.isDir && a.size != b.size) add("size")
    if (a.size == b.size && contentDiffers(a.contentDigest, b.contentDigest)) add("content")
    if (a.mode and PERMISSION_BITS != b.mode and PERMISSION_BITS) add("mode")
    if (a.uid != b.uid || a.gid != b.gid) add("owner")
    if (a.linkName != b.linkName) add("link")
}

/** Whether both content digests are known and differ. */
private fun contentDiffers(a: String?, b: String?): Boolean = a != null && b != null && a != b

/** Builds the merged file tree of the final filesystems [filesA] and [filesB] (normalized path to entry) and rolls it up. */
internal fun buildFileDiffTree(filesA: SortedMap<String, TarFileEntry>, filesB: SortedMap<String, TarFileEntry>): DiffNode {
    val root = DiffNode("/", "")
    root.inA = true
    root.inB = true

    fun nodeFor(path: String, inA: Boolean): DiffNode {
        var node = root
        var start = 0
        while (true) {
            val end = path.indexOf('/', start)
            val part = if (end < 0) path.substring(start) else path.substring(start, end)
            node = node.children.getOrPut(part) { DiffNode(part, if (end < 0) path else path.substring(0, end)) }
            if (inA) node.inA = true else node.inB = true
            if (end < 0) return node
            start = end + 1
        }
    }

    // both maps are sorted, so children are inserted in path order (A's paths first, then the new ones of B)
    for ((path, entry) in filesA) nodeFor(path, inA = true).a = entry
    for ((path, entry) in filesB) nodeFor(path, inA = false).b = entry
    rollUp(root)
    return root
}

/** Computes sizes, counts and changes of [node]'s subtree, children first. Trees are at most [MAX_TAR_PATH_DEPTH] deep. */
private fun rollUp(node: DiffNode) {
    // a path's children may come from the other image only (a file in A, a directory in B), so the own size counts too
    var sizeA = node.a?.takeIf { !it.isDir && !it.isSymlink }?.size ?: 0L
    var sizeB = node.b?.takeIf { !it.isDir && !it.isSymlink }?.size ?: 0L
    var count = 1
    var childChanged = false
    for (child in node.children.values) {
        rollUp(child)
        sizeA += child.sizeA
        sizeB += child.sizeB
        count += child.count
        if (child.change != FileChange.UNCHANGED) childChanged = true
    }
    node.sizeA = if (node.inA) sizeA else 0L
    node.sizeB = if (node.inB) sizeB else 0L
    node.count = count
    val a = node.a
    val b = node.b
    node.changed = if (a != null && b != null) changedAttributes(a, b) else emptyList()
    node.mtimeOnly = a != null && b != null && !a.isDir && node.changed.isEmpty() && a.mtime != b.mtime
    node.change = when {
        !node.inA && node.inB -> FileChange.ADDED
        node.inA && !node.inB -> FileChange.REMOVED
        node.changed.isNotEmpty() || childChanged -> FileChange.MODIFIED
        else -> FileChange.UNCHANGED
    }
}

/** The node of [path] (normalized, without leading `/`) in [root], `null` if neither image has it. */
internal fun findNode(root: DiffNode, path: String): DiffNode? {
    if (path.isEmpty()) return root
    var node = root
    for (part in path.split('/')) node = node.children[part] ?: return null
    return node
}

/**
 * The file diff of [root]'s subtree at [prefix] (a path such as `/usr/lib`; `null` or `/`: all): per path counts and
 * the changed entries, an added or removed directory rolled up into one entry. With a [maxDepth] above 0 (levels below
 * [prefix]) a modified directory at that depth stands for the changes below it: one entry with `children` in its
 * [FileDiffEntry.changed]; the counts still count every path. A [prefix] neither image has gives an empty diff.
 */
internal fun summarizeFiles(root: DiffNode, prefix: String? = null, maxDepth: Int = 0): FilesDiff {
    val normalized = prefix?.let(::normalizeTarPath).orEmpty()
    val start = findNode(root, normalized) ?: return FilesDiff(0, 0, 0, 0, 0, 0, 0, 0, 0, emptyList())
    val tally = FileTally()
    tally.walk(start, depth = 0, maxDepth = maxDepth, emit = true)
    return FilesDiff(
        sizeA = start.sizeA,
        sizeB = start.sizeB,
        delta = start.delta,
        added = tally.added,
        removed = tally.removed,
        modified = tally.modified,
        mtimeOnly = tally.mtimeOnly,
        addedBytes = tally.addedBytes,
        removedBytes = tally.removedBytes,
        entries = tally.entries,
    )
}

/** The counts and entries [summarizeFiles] collects. */
private class FileTally {
    var added = 0
    var removed = 0
    var modified = 0
    var mtimeOnly = 0
    var addedBytes = 0L
    var removedBytes = 0L
    val entries = ArrayList<FileDiffEntry>()

    private val changedPaths: Int get() = added + removed + modified

    /** Counts [node]'s subtree ([depth] levels below the start) and, if [emit], lists its entries (path order). */
    fun walk(node: DiffNode, depth: Int, maxDepth: Int, emit: Boolean) {
        if (node.mtimeOnly) mtimeOnly++
        when (node.change) {
            FileChange.ADDED -> {
                added += node.count
                addedBytes += node.sizeB
                if (emit) entries += node.toEntry()
            }

            FileChange.REMOVED -> {
                removed += node.count
                removedBytes += node.sizeA
                if (emit) entries += node.toEntry()
            }

            FileChange.MODIFIED -> {
                if (node.changed.isNotEmpty()) modified++
                val collapse = emit && maxDepth in 1..depth && node.children.values.any { it.change != FileChange.UNCHANGED }
                if (collapse) {
                    val before = changedPaths
                    for (child in node.children.values) walk(child, depth + 1, maxDepth, emit = false)
                    entries += node.toEntry(below = changedPaths - before)
                } else {
                    if (emit && node.changed.isNotEmpty()) entries += node.toEntry()
                    for (child in node.children.values) walk(child, depth + 1, maxDepth, emit)
                }
            }

            FileChange.UNCHANGED -> for (child in node.children.values) walk(child, depth + 1, maxDepth, emit)
        }
    }
}

/**
 * Every changed path of [root]'s tree in path order, for the tree `diff -t files` draws: also the paths inside an added
 * or removed directory and the directories that only hold changes (empty [FileDiffEntry.changed]).
 */
internal fun changedEntries(root: DiffNode): List<FileDiffEntry> {
    val entries = ArrayList<FileDiffEntry>()
    fun visit(node: DiffNode) {
        if (node.change == FileChange.UNCHANGED) return
        if (node !== root) entries += node.toEntry()
        node.children.values.forEach(::visit)
    }
    visit(root)
    return entries
}

/** How `diff` orders the file changes: by path, or by the size of the change (largest first). */
internal enum class DiffSort(val id: String) {
    NAME("name"),
    SIZE("size"),
}

/** [this] with its entries ordered by [sort]. */
internal fun FilesDiff.sortedBy(sort: DiffSort): FilesDiff = copy(
    entries = when (sort) {
        DiffSort.NAME -> entries.sortedBy { it.path }
        DiffSort.SIZE -> entries.sortedWith(compareByDescending<FileDiffEntry> { abs(it.delta) }.thenBy { it.path })
    },
)

/** The display path of [node]: `/` and its path, directories end with `/`. */
internal fun displayPath(node: DiffNode): String = if (node.isDir && node.path.isNotEmpty()) "/${node.path}/" else "/${node.path}"

/** The entry of this path; [below] is the number of changed paths it stands for when the changes below are not listed. */
private fun DiffNode.toEntry(below: Int? = null): FileDiffEntry {
    val rolled = isDir && change != FileChange.MODIFIED
    val modes = change == FileChange.MODIFIED && "mode" in changed
    val owners = change == FileChange.MODIFIED && "owner" in changed
    val links = change == FileChange.MODIFIED && ("link" in changed || "type" in changed)
    return FileDiffEntry(
        path = displayPath(this),
        change = change,
        type = entryType(entry),
        sizeA = sizeA.takeIf { inA },
        sizeB = sizeB.takeIf { inB },
        delta = delta,
        entries = below ?: count.takeIf { rolled && it > 1 },
        changed = if (below != null) changed + CHILDREN_CHANGED else changed,
        modeA = a?.takeIf { modes }?.let { formatUnixMode(it.mode, it.isDir, it.isSymlink) },
        modeB = b?.takeIf { modes }?.let { formatUnixMode(it.mode, it.isDir, it.isSymlink) },
        ownerA = a?.takeIf { owners }?.let { "${it.uid}:${it.gid}" },
        ownerB = b?.takeIf { owners }?.let { "${it.uid}:${it.gid}" },
        linkA = a?.takeIf { links || change == FileChange.REMOVED }?.linkName,
        linkB = b?.takeIf { links || change == FileChange.ADDED }?.linkName,
        owner = entry?.let { "${it.uid}:${it.gid}" },
    )
}

/** The [FileDiffEntry.changed] attribute of a directory that stands for the changes below it. */
internal const val CHILDREN_CHANGED: String = "children"

/** The config fields in which [a] and [b] differ; environment variables and labels per key. */
internal fun diffMetadata(a: ImageConfig, b: ImageConfig): List<MetadataChange> = buildList {
    fun compare(field: String, valueA: String?, valueB: String?) {
        val left = valueA?.ifEmpty { null }
        val right = valueB?.ifEmpty { null }
        if (left != right) add(MetadataChange(field, left, right))
    }

    fun compareMaps(prefix: String, mapA: Map<String, String>, mapB: Map<String, String>) {
        for (key in (mapA.keys + mapB.keys).sorted()) compare("$prefix.$key", mapA[key], mapB[key])
    }
    val ca = a.config ?: ContainerConfig()
    val cb = b.config ?: ContainerConfig()
    compare("platform", platformText(a.os, a.architecture, a.variant), platformText(b.os, b.architecture, b.variant))
    compare("created", a.created, b.created)
    compare("author", a.author, b.author)
    compare("user", ca.user, cb.user)
    compare("entrypoint", ca.entrypoint?.let(::listText), cb.entrypoint?.let(::listText))
    compare("cmd", ca.cmd?.let(::listText), cb.cmd?.let(::listText))
    compare("shell", ca.shell?.let(::listText), cb.shell?.let(::listText))
    compare("workingDir", ca.workingDir, cb.workingDir)
    compareMaps("env", envMap(ca.env), envMap(cb.env))
    compareMaps("labels", ca.labels, cb.labels)
    compare("exposedPorts", ca.exposedPorts.sorted().joinToString(", "), cb.exposedPorts.sorted().joinToString(", "))
    compare("volumes", ca.volumes.sorted().joinToString(", "), cb.volumes.sorted().joinToString(", "))
    compare("stopSignal", ca.stopSignal, cb.stopSignal)
    compare("healthcheck", ca.healthcheck?.let(::healthcheckText), cb.healthcheck?.let(::healthcheckText))
    compare("onBuild", ca.onBuild.takeIf { it.isNotEmpty() }?.let(::listText), cb.onBuild.takeIf { it.isNotEmpty() }?.let(::listText))
}

private fun envMap(env: List<String>): Map<String, String> = env.associate { it.substringBefore('=') to it.substringAfter('=', "") }

private fun listText(values: List<String>): String = values.joinToString(", ", "[", "]") { "\"$it\"" }

private fun healthcheckText(check: Healthcheck): String = buildString {
    append(listText(check.test))
    if (check.interval != 0L) append(" interval=${check.interval / NANOS_PER_SECOND}s")
    if (check.timeout != 0L) append(" timeout=${check.timeout / NANOS_PER_SECOND}s")
    if (check.startPeriod != 0L) append(" startPeriod=${check.startPeriod / NANOS_PER_SECOND}s")
    if (check.retries != 0) append(" retries=${check.retries}")
}

private const val NANOS_PER_SECOND = 1_000_000_000L

/**
 * The layers of the images [manifestA] and [manifestB] (with their configs [configA] and [configB] for the commands):
 * by digest for the counts, side by side by position for the rows.
 */
internal fun diffLayers(manifestA: ImageManifest, configA: ImageConfig, manifestB: ImageManifest, configB: ImageConfig): LayersDiff {
    val commandsA = nonEmptyCommands(configA)
    val commandsB = nonEmptyCommands(configB)
    val layersA = manifestA.layers
    val layersB = manifestB.layers
    val rows = (0 until maxOf(layersA.size, layersB.size)).map { index ->
        val a = layersA.getOrNull(index)
        val b = layersB.getOrNull(index)
        LayerDiffRow(
            index = index + 1,
            change = when {
                a == null -> FileChange.ADDED
                b == null -> FileChange.REMOVED
                a.digest == b.digest -> FileChange.UNCHANGED
                else -> FileChange.MODIFIED
            },
            digestA = a?.digest?.toString(),
            sizeA = a?.size,
            commandA = a?.let { layerCommand(it, commandsA, index) },
            digestB = b?.digest?.toString(),
            sizeB = b?.size,
            commandB = b?.let { layerCommand(it, commandsB, index) },
        )
    }
    val digestsA = layersA.associateBy { it.digest }
    val digestsB = layersB.associateBy { it.digest }
    val shared = digestsA.filterKeys { it in digestsB }
    val sizeA = layersA.sumOf { it.size }
    val sizeB = layersB.sumOf { it.size }
    return LayersDiff(
        sizeA = sizeA,
        sizeB = sizeB,
        delta = sizeB - sizeA,
        shared = shared.size,
        sharedBytes = shared.values.sumOf { it.size },
        onlyA = digestsA.keys.count { it !in digestsB },
        onlyB = digestsB.keys.count { it !in digestsA },
        rows = rows,
    )
}

private fun nonEmptyCommands(config: ImageConfig): List<String> =
    config.history.filter { !it.emptyLayer }.map { it.createdBy?.trim().orEmpty() }

/** Above this many step pairs the history differs as a whole, not step by step (the comparison is quadratic). */
private const val MAX_HISTORY_CELLS = 4_000_000L

/**
 * The build histories of [a] and [b] compared by command (timestamps differ on every rebuild): the longest common
 * subsequence of steps is unchanged, the rest removed (only in A) or added (only in B).
 */
internal fun diffHistory(a: ImageConfig, b: ImageConfig): HistoryDiff {
    val stepsA = a.history.map { it.createdBy?.trim().orEmpty() to it.emptyLayer }
    val stepsB = b.history.map { it.createdBy?.trim().orEmpty() to it.emptyLayer }
    val keysA = stepsA.map { (command, empty) -> normalizeCommand(command) to empty }
    val keysB = stepsB.map { (command, empty) -> normalizeCommand(command) to empty }
    val pairs = matchSteps(keysA, keysB)
    val lines = ArrayList<HistoryLine>()
    var i = 0
    var j = 0
    fun removed(index: Int) =
        HistoryLine(FileChange.REMOVED, indexA = index + 1, command = stepsA[index].first, emptyLayer = stepsA[index].second)

    fun added(index: Int) =
        HistoryLine(FileChange.ADDED, indexB = index + 1, command = stepsB[index].first, emptyLayer = stepsB[index].second)
    for ((matchA, matchB) in pairs) {
        while (i < matchA) lines += removed(i++)
        while (j < matchB) lines += added(j++)
        lines += HistoryLine(FileChange.UNCHANGED, matchA + 1, matchB + 1, stepsB[matchB].first, stepsB[matchB].second)
        i++
        j++
    }
    while (i < stepsA.size) lines += removed(i++)
    while (j < stepsB.size) lines += added(j++)
    return HistoryDiff(
        stepsA = stepsA.size,
        stepsB = stepsB.size,
        added = lines.count { it.change == FileChange.ADDED },
        removed = lines.count { it.change == FileChange.REMOVED },
        steps = lines,
    )
}

private fun normalizeCommand(command: String): String = command.replace(WHITESPACE, " ").trim()

private val WHITESPACE = Regex("\\s+")

/** The index pairs of a longest common subsequence of [a] and [b], in order; common prefix and suffix are matched first. */
private fun <T> matchSteps(a: List<T>, b: List<T>): List<Pair<Int, Int>> {
    var prefix = 0
    while (prefix < a.size && prefix < b.size && a[prefix] == b[prefix]) prefix++
    var suffix = 0
    while (suffix < a.size - prefix && suffix < b.size - prefix && a[a.size - 1 - suffix] == b[b.size - 1 - suffix]) suffix++
    val result = ArrayList<Pair<Int, Int>>()
    for (k in 0 until prefix) result += k to k
    val midA = a.subList(prefix, a.size - suffix)
    val midB = b.subList(prefix, b.size - suffix)
    if (midA.isNotEmpty() && midB.isNotEmpty() && midA.size.toLong() * midB.size <= MAX_HISTORY_CELLS) {
        result += longestCommonSubsequence(midA, midB).map { (x, y) -> x + prefix to y + prefix }
    }
    for (k in suffix downTo 1) result += a.size - k to b.size - k
    return result
}

private fun <T> longestCommonSubsequence(a: List<T>, b: List<T>): List<Pair<Int, Int>> {
    val width = b.size + 1
    val table = IntArray((a.size + 1) * width)
    for (x in a.indices.reversed()) {
        for (y in b.indices.reversed()) {
            table[x * width + y] = if (a[x] == b[y]) {
                table[(x + 1) * width + y + 1] + 1
            } else {
                maxOf(table[(x + 1) * width + y], table[x * width + y + 1])
            }
        }
    }
    val pairs = ArrayList<Pair<Int, Int>>()
    var x = 0
    var y = 0
    while (x < a.size && y < b.size) {
        when {
            a[x] == b[y] -> {
                pairs += x to y
                x++
                y++
            }

            table[(x + 1) * width + y] >= table[x * width + y + 1] -> x++

            else -> y++
        }
    }
    return pairs
}

/** The info of an image for the report: [name] as given, the manifest [digest], its platform and compressed size. */
internal fun diffImageInfo(
    name: String,
    digest: String,
    manifest: ImageManifest,
    config: ImageConfig,
    manifestDescriptor: Descriptor?,
): DiffImageInfo {
    val variant = config.variant?.takeIf { it.isNotEmpty() }
        ?: manifestDescriptor?.platform?.takeIf { it.os == config.os && it.architecture == config.architecture }?.variant
    return DiffImageInfo(
        name = name,
        digest = digest,
        platform = platformText(config.os, config.architecture, variant),
        layers = manifest.layers.size,
        compressedSizeBytes = manifest.layers.filter { !MediaTypes.isNonDistributable(it.mediaType) }.sumOf { it.size },
        created = config.created?.ifEmpty { null },
    )
}
