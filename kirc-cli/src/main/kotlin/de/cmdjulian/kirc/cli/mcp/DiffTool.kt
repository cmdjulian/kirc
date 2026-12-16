package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.DiffImageInfo
import de.cmdjulian.kirc.cli.DiffNode
import de.cmdjulian.kirc.cli.FileChange
import de.cmdjulian.kirc.cli.FileDiffEntry
import de.cmdjulian.kirc.cli.HistoryLine
import de.cmdjulian.kirc.cli.ImageDiff
import de.cmdjulian.kirc.cli.LayerDiffRow
import de.cmdjulian.kirc.cli.LayerPresence
import de.cmdjulian.kirc.cli.MetadataChange
import de.cmdjulian.kirc.cli.service.DiffRequest
import de.cmdjulian.kirc.cli.service.DiffType
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.diffImages
import de.cmdjulian.kirc.cli.summarizeFiles
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** The default number of entries listed per category (added, removed, modified paths; history steps). */
internal const val DEFAULT_DIFF_LIMIT: Int = 50

/** The `diff` tool: compares two images, by default from their manifests and configs only. */
internal fun diffTool() = KircTool(
    Tool(
        name = "diff",
        title = "Compare two images",
        description = """
            Compares two container images like container-diff. Types 'metadata' (config: user, entrypoint, cmd, env
            and labels per key, ports, volumes, workdir, healthcheck, platform, created), 'layers' (shared by digest,
            only in A or B, compressed sizes) and 'history' (build steps added or removed) read only manifests and
            configs: fast, the default. 'files' downloads and reads every layer of both images (a shared layer once)
            to compare the final filesystems (added, removed, modified paths with size changes, directories rolled
            up); use it only when file changes matter, narrowed with 'path'. Lists are capped at 'limit' entries,
            largest size change first, with a 'truncated' count. Empty sections are left out. Images: registry
            reference, oci:<dir>[:tag], dir:<dir>, archive path or docker-daemon:<name>.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("imageA", "The image to compare from", required = true)
            string("imageB", "The image to compare to", required = true)
            string("platform", "os/arch[/variant] of both images (default: this machine's, else the first of the index)")
            strings("types", "What to compare: metadata, layers, history, files, all (default: metadata, layers, history)")
            string("path", "files: only paths under this directory, e.g. /usr/lib")
            integer("limit", "Entries listed per category", minimum = 1, default = DEFAULT_DIFF_LIMIT.toLong())
            registryOptions()
        },
        annotations = readOnlyAnnotations("Compare two images"),
    ),
    readOnly = true,
) { args, progress ->
    val types = DiffType.parse(args.strings("types")).ifEmpty { DiffType.WITHOUT_LAYERS }
    val path = args.string("path")?.takeIf { it.isNotBlank() }
    if (path != null && DiffType.FILES !in types) throw InvalidRequestException("'path' filters the files diff: add 'files' to types")
    val limit = args.int("limit") ?: DEFAULT_DIFF_LIMIT
    if (limit < 1) throw InvalidRequestException("argument 'limit' must be at least 1")
    val request = DiffRequest(
        imageA = args.requiredString("imageA"),
        imageB = args.requiredString("imageB"),
        platform = args.string("platform"),
        types = types,
        access = args.access(),
    )
    val output = diffToolOutput(diffImages(request, progress), path, limit)
    ToolOutcome(diffToolSummary(output), encode(DiffToolOutput.serializer(), output))
}

/** The result of the `diff` tool: both images, then only the sections that hold differences. */
@Serializable
internal data class DiffToolOutput(
    val a: DiffToolImage,
    val b: DiffToolImage,
    val types: List<String>,
    val identical: Boolean = false,
    val metadata: List<MetadataChange>? = null,
    val layers: DiffToolLayers? = null,
    val history: DiffToolHistory? = null,
    val files: DiffToolFiles? = null,
)

/** An image of the diff: as given, its manifest digest, platform and compressed size. */
@Serializable
internal data class DiffToolImage(val image: String, val digest: String, val platform: String, val compressedSizeBytes: Long)

/** The layers that differ: compressed sizes, the shared ones counted, the others listed. */
@Serializable
internal data class DiffToolLayers(
    val sizeA: Long,
    val sizeB: Long,
    val delta: Long = 0,
    val shared: Int = 0,
    val sharedBytes: Long = 0,
    val onlyA: List<DiffToolLayer> = emptyList(),
    val onlyB: List<DiffToolLayer> = emptyList(),
)

/** A layer in one image only: its position (1 = base), short digest, compressed size and shortened command. */
@Serializable
internal data class DiffToolLayer(val index: Int, val digest: String, val size: Long, val command: String)

/** The build steps only in A (removed) or only in B (added), shortened. */
@Serializable
internal data class DiffToolHistory(
    val removed: List<DiffToolStep> = emptyList(),
    val added: List<DiffToolStep> = emptyList(),
    val truncated: Int = 0,
)

/** A build step: its position in its image (1 = first) and shortened command. */
@Serializable
internal data class DiffToolStep(val index: Int, val command: String)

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
)

/** The paths of one kind of change: how many (per path), their bytes, the listed paths and how many were left out. */
@Serializable
internal data class DiffToolFileGroup(val count: Int, val bytes: Long = 0, val paths: List<DiffToolPath>, val truncated: Int = 0)

/** A changed path: a directory ends with `/` and stands for its [entries]; [changed] names what differs in a modified one. */
@Serializable
internal data class DiffToolPath(
    val path: String,
    val size: Long? = null,
    val sizeA: Long? = null,
    val sizeB: Long? = null,
    val entries: Int? = null,
    val changed: List<String> = emptyList(),
)

/** The compact tool result of [diff]: files under [path], at most [limit] entries per list. */
internal fun diffToolOutput(diff: ImageDiff, path: String?, limit: Int): DiffToolOutput {
    val report = diff.report
    return DiffToolOutput(
        a = report.imageA.toTool(),
        b = report.imageB.toTool(),
        types = report.types,
        identical = report.identical,
        metadata = report.metadata?.takeIf { it.isNotEmpty() },
        layers = report.layers?.takeIf { it.onlyA + it.onlyB > 0 }?.let { layers ->
            DiffToolLayers(
                sizeA = layers.sizeA,
                sizeB = layers.sizeB,
                delta = layers.delta,
                shared = layers.shared,
                sharedBytes = layers.sharedBytes,
                onlyA = layers.rows.filter { it.presence == LayerPresence.ONLY_A }.map { it.toTool(it.indexA) },
                onlyB = layers.rows.filter { it.presence == LayerPresence.ONLY_B }.map { it.toTool(it.indexB) },
            )
        },
        history = report.history?.takeIf { it.added + it.removed > 0 }?.let { history ->
            val changed = history.steps.filter { it.change != FileChange.UNCHANGED }
            val listed = changed.take(limit)
            DiffToolHistory(
                removed = listed.filter { it.change == FileChange.REMOVED }.map { it.toTool(it.indexA) },
                added = listed.filter { it.change == FileChange.ADDED }.map { it.toTool(it.indexB) },
                truncated = changed.size - listed.size,
            )
        },
        files = diff.fileTree?.let { filesOutput(it, path, limit) },
    )
}

private fun filesOutput(root: DiffNode, path: String?, limit: Int): DiffToolFiles {
    val files = summarizeFiles(root, path)

    fun group(change: FileChange, count: Int, bytes: Long, toPath: (FileDiffEntry) -> DiffToolPath): DiffToolFileGroup? {
        if (count == 0) return null
        val entries =
            files.entries.filter { it.change == change }.sortedWith(compareByDescending<FileDiffEntry> { abs(it.delta) }.thenBy { it.path })
        return DiffToolFileGroup(count, bytes, entries.take(limit).map(toPath), entries.size - minOf(limit, entries.size))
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
            val sized = "size" in entry.changed
            DiffToolPath(entry.path, sizeA = entry.sizeA.takeIf { sized }, sizeB = entry.sizeB.takeIf { sized }, changed = entry.changed)
        },
        mtimeOnly = files.mtimeOnly,
    )
}

private fun DiffImageInfo.toTool() = DiffToolImage(name, digest, platform, compressedSizeBytes)

private fun LayerDiffRow.toTool(index: Int?) =
    DiffToolLayer(index ?: 0, digest.take(SHORT_DIGEST_LENGTH), sizeBytes, shortenCommand(command))

private fun HistoryLine.toTool(index: Int?) = DiffToolStep(index ?: 0, shortenCommand(command))

/** The one-line summary of [output] for the model. */
internal fun diffToolSummary(output: DiffToolOutput): String {
    val head = "${output.a.image} → ${output.b.image} (${output.b.platform})"
    if (output.identical) return "$head: identical (same manifest ${output.a.digest})"
    val parts = buildList {
        if ("metadata" in output.types) add("${output.metadata?.size ?: 0} metadata changes")
        if ("layers" in output.types) {
            val layers = output.layers
            add(
                if (layers ==
                    null
                ) {
                    "same layers"
                } else {
                    "layers ${layers.shared} shared, ${layers.onlyA.size} only A, ${layers.onlyB.size} only B (${signed(layers.delta)} bytes)"
                },
            )
        }
        if ("history" in output.types) {
            val history = output.history
            val more = if (history != null && history.truncated > 0) " +${history.truncated} more" else ""
            add(if (history == null) "same history" else "history +${history.added.size} -${history.removed.size}$more")
        }
        output.files?.let { files ->
            add(
                "files +${files.added?.count ?: 0} -${files.removed?.count ?: 0} ~${files.modified?.count ?: 0} (${signed(files.delta)} bytes)",
            )
        }
    }
    return "$head: ${parts.joinToString(", ")}"
}

private fun signed(value: Long): String = if (value > 0) "+$value" else "$value"
