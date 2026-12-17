package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.CHILDREN_CHANGED
import de.cmdjulian.kirc.cli.DiffImageInfo
import de.cmdjulian.kirc.cli.DiffNode
import de.cmdjulian.kirc.cli.FileChange
import de.cmdjulian.kirc.cli.FileDiff
import de.cmdjulian.kirc.cli.FileDiffEntry
import de.cmdjulian.kirc.cli.FileVersion
import de.cmdjulian.kirc.cli.HistoryLine
import de.cmdjulian.kirc.cli.ImageDiff
import de.cmdjulian.kirc.cli.LayerDiffRow
import de.cmdjulian.kirc.cli.MetadataChange
import de.cmdjulian.kirc.cli.PackageChange
import de.cmdjulian.kirc.cli.PackageVersion
import de.cmdjulian.kirc.cli.PackagesDiff
import de.cmdjulian.kirc.cli.SizeDiff
import de.cmdjulian.kirc.cli.VersionChange
import de.cmdjulian.kirc.cli.findNode
import de.cmdjulian.kirc.cli.normalizeTarPath
import de.cmdjulian.kirc.cli.service.DiffRequest
import de.cmdjulian.kirc.cli.service.DiffSelection
import de.cmdjulian.kirc.cli.service.DiffType
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.diffImages
import de.cmdjulian.kirc.cli.summarizeFiles
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** The default number of entries listed per category (changed packages, added paths, history steps, ...). */
internal const val DEFAULT_DIFF_LIMIT: Int = 20

/** The most unified diff lines a `file` comparison returns. */
internal const val MAX_FILE_DIFF_LINES: Int = 400

/** The `diff` tool: compares two images, by default from their manifests, configs and a few bytes per layer only. */
internal fun diffTool() = KircTool(
    Tool(
        name = "diff",
        title = "Compare two images",
        description = """
            Compares two container images. Types: 'size' (compressed and estimated uncompressed size), 'metadata'
            (config: user, entrypoint, cmd, env and labels per key, ports, volumes, workdir, healthcheck, platform,
            created), 'history' (build steps added or removed) and 'layers' (side by side by position) read no whole
            layer: fast, the default. 'packages' detects the OS and language packages in the layers of both images
            and lists version changes (upgraded/downgraded), added and removed packages; 'files' compares the final
            filesystems (added, removed, modified paths, directories rolled up; narrow it with 'path', cap it with
            'depth': a directory at that depth stands for the changes below it, 'changed' holding 'children'). Both read
            every layer, so ask for them only when needed. 'file=PATH' (repeatable, combinable) adds a unified diff of
            that file (or size and sha256 of a binary one), reading only the layers down to it. Counts come first, lists are capped at
            'limit' with a 'truncated' count. Empty sections are left out. Images: registry reference,
            oci:<dir>[:tag], dir:<dir>, archive path or docker-daemon:<name>.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("imageA", "The image to compare from", required = true)
            string("imageB", "The image to compare to", required = true)
            string("platform", "os/arch[/variant] of both images (default: this machine's, else the first of the index)")
            strings(
                "types",
                "What to compare: size, metadata, history, layers, packages, files, all, file=PATH (e.g. file=/etc/passwd) " +
                    "(default: size, metadata, history, layers)",
            )
            string("path", "files: only paths under this directory, e.g. /usr/lib")
            integer("limit", "Entries listed per category, 0 for all", minimum = 0, default = DEFAULT_DIFF_LIMIT.toLong())
            integer(
                "depth",
                "files: levels below 'path' listed, deeper changes counted into the directory at that depth (default: all)",
                minimum = 1,
            )
            registryOptions()
        },
        annotations = readOnlyAnnotations("Compare two images"),
    ),
    readOnly = true,
) { args, progress ->
    val selection = DiffSelection.parse(args.strings("types"))
    val types = if (selection.isEmpty()) DiffType.WITHOUT_LAYERS else selection.types
    val path = args.string("path")?.takeIf { it.isNotBlank() }
    if (path != null && DiffType.FILES !in types) throw InvalidRequestException("'path' filters the files diff: add 'files' to types")
    val raw = args.int("limit") ?: DEFAULT_DIFF_LIMIT
    if (raw < 0) throw InvalidRequestException("argument 'limit' must not be negative (0 lists all)")
    val limit = allIfZero(raw)
    val depth = args.int("depth")
    if (depth != null && depth < 1) throw InvalidRequestException("argument 'depth' must be at least 1")
    if (depth != null && DiffType.FILES !in types) throw InvalidRequestException("'depth' caps the files diff: add 'files' to types")
    val request = DiffRequest(
        imageA = args.requiredString("imageA"),
        imageB = args.requiredString("imageB"),
        platform = args.string("platform"),
        types = types,
        files = selection.files,
        access = args.access(),
    )
    val output = diffToolOutput(diffImages(request, progress), path, limit, depth ?: 0)
    ToolOutcome(diffToolSummary(output), encode(DiffToolOutput.serializer(), output))
}

/** The result of the `diff` tool: both images, then only the sections that hold differences. */
@Serializable
internal data class DiffToolOutput(
    val a: DiffToolImage,
    val b: DiffToolImage,
    val types: List<String>,
    val identical: Boolean = false,
    val size: SizeDiff? = null,
    val metadata: DiffToolMetadata? = null,
    val history: DiffToolHistory? = null,
    val layers: DiffToolLayers? = null,
    val packages: DiffToolPackages? = null,
    val files: DiffToolFiles? = null,
    val fileDiffs: List<DiffToolFile> = emptyList(),
)

/** An image of the diff: as given, its manifest digest, platform and compressed size. */
@Serializable
internal data class DiffToolImage(val image: String, val digest: String, val platform: String, val compressedSizeBytes: Long)

/** The config fields that differ: how many, the first ones, how many were left out. */
@Serializable
internal data class DiffToolMetadata(val count: Int, val changes: List<MetadataChange>, val truncated: Int = 0)

/** The layers: compressed sizes, digests both have or one only, and the positions whose layer differs. */
@Serializable
internal data class DiffToolLayers(
    val sizeA: Long,
    val sizeB: Long,
    val delta: Long = 0,
    val shared: Int = 0,
    val sharedBytes: Long = 0,
    val onlyA: Int = 0,
    val onlyB: Int = 0,
    val changed: List<DiffToolLayer> = emptyList(),
    val truncated: Int = 0,
)

/** A position (1 = base) whose layer differs: short digests, compressed sizes and the shortened command of each side. */
@Serializable
internal data class DiffToolLayer(
    val index: Int,
    val change: FileChange,
    val digestA: String? = null,
    val sizeA: Long? = null,
    val digestB: String? = null,
    val sizeB: Long? = null,
    val command: String,
)

/**
 * The build steps only in A (removed) or only in B (added), shortened: [removedCount] and [addedCount] in all, the
 * first of them listed, [truncated] left out (listed + truncated = removedCount + addedCount).
 */
@Serializable
internal data class DiffToolHistory(
    val removedCount: Int = 0,
    val addedCount: Int = 0,
    val removed: List<DiffToolStep> = emptyList(),
    val added: List<DiffToolStep> = emptyList(),
    val truncated: Int = 0,
)

/** A build step: its position in its image (1 = first) and shortened command. */
@Serializable
internal data class DiffToolStep(val index: Int, val command: String)

/**
 * The packages detected in the layers: counts, the operating systems, then capped lists of `type name a → b`
 * ([changed], with `↑` upgraded, `↓` downgraded or `~` undecidable), `type name version` ([added], [removed]).
 */
@Serializable
internal data class DiffToolPackages(
    val packagesA: Int,
    val packagesB: Int,
    val osA: String? = null,
    val osB: String? = null,
    val upgraded: Int = 0,
    val downgraded: Int = 0,
    val changedCount: Int = 0,
    val addedCount: Int = 0,
    val removedCount: Int = 0,
    val changed: List<String> = emptyList(),
    val added: List<String> = emptyList(),
    val removed: List<String> = emptyList(),
    val truncated: Int = 0,
    val notes: List<String> = emptyList(),
)

/** The file changes under [path] (all if absent): sizes, then one capped group per kind of change. */
@Serializable
internal data class DiffToolFiles(
    val path: String? = null,
    val sizeA: Long,
    val sizeB: Long,
    val delta: Long = 0,
    val added: DiffToolFileGroup? = null,
    val removed: DiffToolFileGroup? = null,
    val modified: DiffToolFileGroup? = null,
    val mtimeOnly: Int = 0,
    /** Why nothing is listed when [path] exists in neither image (a typo, a path of another image). */
    val note: String? = null,
)

/**
 * The paths of one kind of change: [count] entries (a directory at the depth cap, or added or removed whole, is one
 * entry standing for the paths below it), their bytes, the listed ones and how many were left out (listed + truncated
 * = count). [pathCount] counts every changed path, below such directories too, where that differs.
 */
@Serializable
internal data class DiffToolFileGroup(
    val count: Int,
    val bytes: Long = 0,
    val paths: List<DiffToolPath>,
    val truncated: Int = 0,
    val pathCount: Int? = null,
)

/**
 * A changed path: a directory ends with `/` and stands for its [entries]; [changed] names what differs in a modified
 * one, `children` for a directory at the depth cap that stands for the [entries] changed paths below it.
 */
@Serializable
internal data class DiffToolPath(
    val path: String,
    val size: Long? = null,
    val sizeA: Long? = null,
    val sizeB: Long? = null,
    val entries: Int? = null,
    val changed: List<String> = emptyList(),
)

/** One file compared: per image size, sha256 and layer (absent: [missingA]/[missingB]), and the unified diff of a text file. */
@Serializable
internal data class DiffToolFile(
    val path: String,
    val change: FileChange,
    val a: FileVersion? = null,
    val b: FileVersion? = null,
    val missingA: String? = null,
    val missingB: String? = null,
    val binary: Boolean = false,
    val tooLarge: Boolean = false,
    val diff: String? = null,
    val truncatedLines: Int = 0,
)

/** The compact tool result of [diff]: files under [path] down to [depth] levels (0: all), at most [limit] entries per list. */
internal fun diffToolOutput(diff: ImageDiff, path: String?, limit: Int, depth: Int = 0): DiffToolOutput {
    val report = diff.report
    return DiffToolOutput(
        a = report.imageA.toTool(),
        b = report.imageB.toTool(),
        types = report.types,
        identical = report.identical,
        size = report.size,
        metadata = report.metadata?.takeIf {
            it.isNotEmpty()
        }?.let { DiffToolMetadata(it.size, it.take(limit), (it.size - limit).coerceAtLeast(0)) },
        history = report.history?.takeIf { it.added + it.removed > 0 }?.let { history ->
            val changed = history.steps.filter { it.change != FileChange.UNCHANGED }
            val listed = changed.take(limit)
            DiffToolHistory(
                removedCount = changed.count { it.change == FileChange.REMOVED },
                addedCount = changed.count { it.change == FileChange.ADDED },
                removed = listed.filter { it.change == FileChange.REMOVED }.map { it.toTool(it.indexA) },
                added = listed.filter { it.change == FileChange.ADDED }.map { it.toTool(it.indexB) },
                truncated = changed.size - listed.size,
            )
        },
        layers = report.layers?.takeIf { layers -> layers.rows.any { it.change != FileChange.UNCHANGED } }?.let { layers ->
            val changed = layers.rows.filter { it.change != FileChange.UNCHANGED }
            DiffToolLayers(
                sizeA = layers.sizeA,
                sizeB = layers.sizeB,
                delta = layers.delta,
                shared = layers.shared,
                sharedBytes = layers.sharedBytes,
                onlyA = layers.onlyA,
                onlyB = layers.onlyB,
                changed = changed.take(limit).map { it.toTool() },
                truncated = (changed.size - limit).coerceAtLeast(0),
            )
        },
        packages = report.packages?.let { packagesOutput(it, limit) },
        files = diff.fileTree?.let { filesOutput(it, path, limit, depth) },
        fileDiffs = report.fileDiffs.orEmpty().map { it.toTool() },
    )
}

private fun packagesOutput(packages: PackagesDiff, limit: Int): DiffToolPackages {
    val changed = packages.changed.take(limit)
    val added = packages.added.take(limit)
    val removed = packages.removed.take(limit)
    val total = packages.changed.size + packages.added.size + packages.removed.size
    return DiffToolPackages(
        packagesA = packages.packagesA,
        packagesB = packages.packagesB,
        osA = packages.osA,
        osB = packages.osB,
        upgraded = packages.changed.count { it.direction == VersionChange.UPGRADED },
        downgraded = packages.changed.count { it.direction == VersionChange.DOWNGRADED },
        changedCount = packages.changed.size,
        addedCount = packages.added.size,
        removedCount = packages.removed.size,
        changed = changed.map(PackageChange::toTool),
        added = added.map(PackageVersion::toTool),
        removed = removed.map(PackageVersion::toTool),
        truncated = total - changed.size - added.size - removed.size,
        notes = packages.notes,
    )
}

private fun PackageChange.toTool(): String {
    val marker = when (direction) {
        VersionChange.UPGRADED -> "↑"
        VersionChange.DOWNGRADED -> "↓"
        VersionChange.CHANGED -> "~"
    }
    return "$type $name $a → $b $marker"
}

private fun PackageVersion.toTool(): String = "$type $name $version"

private fun filesOutput(root: DiffNode, path: String?, limit: Int, depth: Int): DiffToolFiles {
    val files = summarizeFiles(root, path, depth)

    fun group(change: FileChange, count: Int, bytes: Long, toPath: (FileDiffEntry) -> DiffToolPath): DiffToolFileGroup? {
        if (count == 0) return null
        val entries =
            files.entries.filter { it.change == change }.sortedWith(compareByDescending<FileDiffEntry> { abs(it.delta) }.thenBy { it.path })
        val listed = entries.take(limit)
        return DiffToolFileGroup(entries.size, bytes, listed.map(toPath), entries.size - listed.size, count.takeIf { it != entries.size })
    }
    return DiffToolFiles(
        path = path,
        sizeA = files.sizeA,
        sizeB = files.sizeB,
        delta = files.delta,
        added = group(FileChange.ADDED, files.added, files.addedBytes) { DiffToolPath(it.path, size = it.sizeB, entries = it.entries) },
        removed = group(FileChange.REMOVED, files.removed, files.removedBytes) {
            DiffToolPath(it.path, size = it.sizeA, entries = it.entries)
        },
        modified = group(FileChange.MODIFIED, files.modified, 0) { entry ->
            val below = CHILDREN_CHANGED in entry.changed
            val sized = "size" in entry.changed || below
            DiffToolPath(
                entry.path,
                sizeA = entry.sizeA.takeIf { sized },
                sizeB = entry.sizeB.takeIf { sized },
                entries = entry.entries.takeIf { below },
                changed = entry.changed,
            )
        },
        mtimeOnly = files.mtimeOnly,
        note = path?.takeIf { findNode(root, normalizeTarPath(it).orEmpty()) == null }?.let { "$it exists in neither image" },
    )
}

private fun FileDiff.toTool(): DiffToolFile {
    val lines = diff.orEmpty()
    return DiffToolFile(
        path = path,
        change = change,
        a = a,
        b = b,
        missingA = missingA,
        missingB = missingB,
        binary = binary,
        tooLarge = tooLarge,
        diff = diff?.take(MAX_FILE_DIFF_LINES)?.joinToString("\n"),
        truncatedLines = (lines.size - MAX_FILE_DIFF_LINES).coerceAtLeast(0),
    )
}

private fun DiffImageInfo.toTool() = DiffToolImage(name, digest, platform, compressedSizeBytes)

private fun LayerDiffRow.toTool() = DiffToolLayer(
    index = index,
    change = change,
    digestA = digestA?.take(SHORT_DIGEST_LENGTH),
    sizeA = sizeA,
    digestB = digestB?.take(SHORT_DIGEST_LENGTH),
    sizeB = sizeB,
    command = shortenCommand(commandB ?: commandA.orEmpty()),
)

private fun HistoryLine.toTool(index: Int?) = DiffToolStep(index ?: 0, shortenCommand(command))

/** The one-line summary of [output] for the model. */
internal fun diffToolSummary(output: DiffToolOutput): String {
    val head = "${output.a.image} → ${output.b.image} (${output.b.platform})"
    if (output.identical) return "$head: identical (same manifest ${output.a.digest})"
    val parts = buildList {
        output.size?.let { size -> add("size ${signed(size.compressedB - size.compressedA)} bytes compressed") }
        if ("metadata" in output.types) add("${output.metadata?.count ?: 0} metadata changes")
        if ("history" in output.types) {
            val history = output.history
            add(if (history == null) "same history" else "history +${history.addedCount} -${history.removedCount}")
        }
        if ("layers" in output.types) {
            val layers = output.layers
            add(if (layers == null) "same layers" else "layers ${layers.shared} shared, ${layers.onlyA} only A, ${layers.onlyB} only B")
        }
        output.packages?.let { packages ->
            add(
                "packages ${packages.changedCount} changed (${packages.upgraded} up, ${packages.downgraded} down), " +
                    "${packages.addedCount} added, ${packages.removedCount} removed",
            )
        }
        output.files?.let { files ->
            add(
                files.note
                    ?: "files +${files.added.paths()} -${files.removed.paths()} ~${files.modified.paths()} (${signed(files.delta)} bytes)",
            )
        }
        output.fileDiffs.forEach { add("${it.path} ${fileVerdict(it)}") }
    }
    return "$head: ${parts.joinToString(", ")}"
}

private fun fileVerdict(file: DiffToolFile): String = when (file.change) {
    FileChange.ADDED -> "only in B (A: ${file.missingA})"

    FileChange.REMOVED -> "only in A (B: ${file.missingB})"

    FileChange.UNCHANGED -> "identical content"

    FileChange.MODIFIED -> when {
        file.binary -> "binary, differs"
        file.tooLarge -> "too large for a line diff, differs"
        else -> "differs"
    }
}

/** How many paths [this] group counts, below its directories too. */
private fun DiffToolFileGroup?.paths(): Int = this?.let { it.pathCount ?: it.count } ?: 0

private fun signed(value: Long): String = if (value > 0) "+$value" else "$value"
