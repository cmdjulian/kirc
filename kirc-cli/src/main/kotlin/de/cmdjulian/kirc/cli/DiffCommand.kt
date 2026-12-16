package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import de.cmdjulian.kirc.cli.service.DiffRequest
import de.cmdjulian.kirc.cli.service.DiffType
import de.cmdjulian.kirc.cli.service.diffImages

/**
 * `kirc diff`: compares two images like container-diff. On a terminal it opens an explorer like dive's, else (or with
 * `--plain`) it prints a report; `--json` prints the [DiffReport]. [progressRenderer] creates the progress renderer of
 * the layer downloads (replaceable in tests), [interactiveTerminal] tells whether stdout is a terminal and [explore]
 * runs the explorer.
 */
internal class DiffCommand(
    private val progressRenderer: (quiet: Boolean) -> ProgressRenderer = { ProgressRenderer(it) },
    private val interactiveTerminal: () -> Boolean = DiveTui::isStdoutTerminal,
    private val explore: suspend (ImageDiff) -> Unit = { DiveTui.runView(DiffView(DiffTuiState(it)), "diff", "--plain or --json") },
) : CoreSuspendingCliktCommand(name = "diff") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("diff", default = "current platform, else the first")
    private val types: List<String> by option(
        "-t",
        "--type",
        help = "What to compare: metadata, layers, history, files or all; repeat or separate with commas (default: all)",
    ).multiple()
    private val jsonOutput: Boolean by option("--json", help = "Print the differences as JSON").flag()
    private val plain: Boolean by option(
        "--plain",
        "--ci",
        help = "Print a plain text report instead of opening the explorer (the default when stdout is no terminal)",
    ).flag()
    private val parallelism: Int by option("--parallelism", help = "Concurrent layer downloads / analyses").int().default(
        DEFAULT_PARALLELISM,
    )
    private val maxEntries: Long by option(
        "--max-entries",
        help = "Abort if both images have more layer entries than this in total (guards memory against crafted layers)",
    ).long().default(DiveLimits.DEFAULT_MAX_ENTRIES)
    private val maxPathLength: Int by option(
        "--max-path-length",
        help = "Abort if a layer entry path or symlink target is longer than this many characters",
    ).int().default(DiveLimits.DEFAULT_MAX_PATH_LENGTH)
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress download progress output").flag()
    private val imageA: String by argument("IMAGE_A", help = "The image to compare from")
    private val imageB: String by argument("IMAGE_B", help = "The image to compare to")

    override fun help(context: Context): String =
        "Compare two images: config, layers, build history and files (like container-diff), explored interactively like dive."

    override fun helpEpilog(context: Context): String = """
        |**Types:** metadata, layers and history read only the manifests and configs; files downloads the layers of both
        |images (a layer both share is read once) and compares the final filesystems: added, removed and modified paths
        |(size, mode, owner, symlink target or type), directories rolled up.
        |
        |**Locations:**
        |
        || Prefix / Syntax | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || ./dir / oci: | Local OCI image layout directory | ./alpine-layout |
        || dir: | Plain directory (manifest.json + blobs) | dir:/tmp/alpine-dir |
        || *.tar / archive: | Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst, or - for stdin) | alpine.tar.gz |
        || docker-daemon: | Local Docker daemon | docker-daemon:alpine:3.21 |
    """.trimMargin()

    override suspend fun run() {
        val global = globalConfig()
        val effectiveJson = jsonOutput || global.json
        if (plain && jsonOutput) throw UsageError("--plain and --json exclude each other")
        val selectedTypes = usageErrors { DiffType.parse(types) }.ifEmpty { DiffType.ALL }
        val request = DiffRequest(
            imageA = imageA,
            imageB = imageB,
            platform = platform.platforms.singleOrNull(),
            types = selectedTypes,
            parallelism = parallelism,
            maxEntries = maxEntries,
            maxPathLength = maxPathLength,
            access = registryAccess(auth, tls),
        )
        usageErrors { request.validate() }
        val _ = platform.selectedPlatform() // more than one platform fails before any request
        val interactive = !effectiveJson && !plain && !global.noInput && interactiveTerminal()
        val effectiveQuiet = quiet || global.quiet || effectiveJson
        val diff = progressRenderer(effectiveQuiet).use { renderer -> usageErrors { diffImages(request, renderer) } }
        when {
            effectiveJson -> println(CliJson.encodeToString(DiffReport.serializer(), diff.report))
            interactive -> explore(diff)
            else -> plainDiffReport(diff.report).forEach(::println)
        }
    }
}

/** The plain text report of [report], one section per compared type like container-diff; image strings sanitized. */
internal fun plainDiffReport(report: DiffReport): List<String> = buildList {
    fun image(label: String, info: DiffImageInfo) {
        add(
            "Image $label: ${clean(info.name)} (${clean(info.platform)}, ${info.layers} layers, ${ProgressRenderer.formatBytes(
                info.compressedSizeBytes,
            )})",
        )
        add("  Digest: ${info.digest}")
    }
    image("A", report.imageA)
    image("B", report.imageB)
    if (report.identical) {
        add("")
        add("The images are identical (same manifest digest).")
        return@buildList
    }
    report.metadata?.let { addAll(metadataSection(it)) }
    report.layers?.let { addAll(layersSection(it)) }
    report.history?.let { addAll(historySection(it)) }
    report.files?.let { addAll(filesSection(it)) }
}

private fun section(title: String): List<String> = listOf("", "-----$title-----", "")

private fun metadataSection(changes: List<MetadataChange>): List<String> = buildList {
    addAll(section("Metadata"))
    if (changes.isEmpty()) {
        add("No metadata differences.")
        return@buildList
    }
    add("Metadata differences:")
    addAll(
        table(
            listOf("FIELD", "IMAGE A", "IMAGE B"),
            changes.map { listOf(it.field, it.a?.let(::clean) ?: "(none)", it.b?.let(::clean) ?: "(none)") },
        ),
    )
}

private fun layersSection(layers: LayersDiff): List<String> = buildList {
    addAll(section("Layers"))
    add("Compressed size: ${sizeChange(layers.sizeA, layers.sizeB)}")
    add("Shared layers: ${layers.shared} (${ProgressRenderer.formatBytes(layers.sharedBytes)})")
    for ((title, presence) in listOf("Layers only in A:" to LayerPresence.ONLY_A, "Layers only in B:" to LayerPresence.ONLY_B)) {
        val rows = layers.rows.filter { it.presence == presence }
        add("")
        if (rows.isEmpty()) {
            add("$title none")
            continue
        }
        add(title)
        addAll(
            table(
                listOf("#", "DIGEST", "SIZE", "COMMAND"),
                rows.map {
                    listOf(
                        "${it.indexA ?: it.indexB}",
                        it.digest.take(SHORT_DIGEST),
                        ProgressRenderer.formatBytes(it.sizeBytes),
                        truncatePlain(clean(it.command), MAX_COMMAND),
                    )
                },
            ),
        )
    }
}

private fun historySection(history: HistoryDiff): List<String> = buildList {
    addAll(section("History"))
    if (history.added == 0 && history.removed == 0) {
        add("No history differences (${history.stepsA} steps).")
        return@buildList
    }
    add("History steps: ${history.stepsA} in A, ${history.stepsB} in B; -${history.removed} only in A, +${history.added} only in B")
    for (step in history.steps) {
        val marker = when (step.change) {
            FileChange.ADDED -> "+"
            FileChange.REMOVED -> "-"
            else -> " "
        }
        add("$marker ${truncatePlain(clean(step.command), MAX_COMMAND)}")
    }
}

private fun filesSection(files: FilesDiff): List<String> = buildList {
    addAll(section("Files"))
    add("Size: ${sizeChange(files.sizeA, files.sizeB)}")
    add(
        "${files.added} added, ${files.removed} removed, ${files.modified} modified" +
            if (files.mtimeOnly > 0) ", ${files.mtimeOnly} with a new mtime only" else "",
    )
    fun group(title: String, change: FileChange, header: List<String>, row: (FileDiffEntry) -> List<String>) {
        val entries = files.entries.filter { it.change == change }
        add("")
        if (entries.isEmpty()) {
            add("$title None")
            return
        }
        add(title)
        addAll(table(header, entries.map(row)))
    }
    group("These entries have been added to B:", FileChange.ADDED, listOf("FILE", "SIZE")) {
        listOf(clean(it.path) + entriesSuffix(it), ProgressRenderer.formatBytes(it.sizeB ?: 0))
    }
    group("These entries have been deleted from A:", FileChange.REMOVED, listOf("FILE", "SIZE")) {
        listOf(clean(it.path) + entriesSuffix(it), ProgressRenderer.formatBytes(it.sizeA ?: 0))
    }
    group("These entries have been changed between A and B:", FileChange.MODIFIED, listOf("FILE", "SIZE A", "SIZE B", "CHANGED")) {
        listOf(
            clean(it.path),
            ProgressRenderer.formatBytes(it.sizeA ?: 0),
            ProgressRenderer.formatBytes(it.sizeB ?: 0),
            modifiedDetail(it),
        )
    }
}

private fun entriesSuffix(entry: FileDiffEntry): String = entry.entries?.let { " (${it - 1} entries)" }.orEmpty()

private fun modifiedDetail(entry: FileDiffEntry): String = entry.changed.joinToString(", ") { attribute ->
    when (attribute) {
        "mode" -> "mode ${entry.modeA} → ${entry.modeB}"
        "owner" -> "owner ${entry.ownerA} → ${entry.ownerB}"
        "link" -> "link ${entry.linkA?.let(::clean) ?: "(none)"} → ${entry.linkB?.let(::clean) ?: "(none)"}"
        else -> attribute
    }
}

/** [rows] under [header] in columns two spaces apart; the last column is not padded. */
private fun table(header: List<String>, rows: List<List<String>>): List<String> {
    val all = listOf(header) + rows
    val widths = header.indices.map { column -> all.maxOf { it[column].length } }
    return all.map { row ->
        row.mapIndexed { i, cell -> if (i == row.lastIndex) cell else cell.padEnd(widths[i]) }.joinToString("  ").trimEnd()
    }
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)

private const val SHORT_DIGEST = 19
private const val MAX_COMMAND = 100
