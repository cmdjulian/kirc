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
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import de.cmdjulian.kirc.cli.service.DiffRequest
import de.cmdjulian.kirc.cli.service.DiffSelection
import de.cmdjulian.kirc.cli.service.DiffType
import de.cmdjulian.kirc.cli.service.diffImages

/**
 * `kirc diff`: compares two images in the types asked for (by default sizes, config and packages) and prints a report
 * (the file changes drawn as a tree, `--depth` levels deep), plus the unified diff of each file `-t file=PATH` names;
 * `--json` prints the [DiffReport]. [progressView] creates the progress view, shown when `enabled` (replaceable in tests).
 */
internal class DiffCommand(private val progressView: (enabled: Boolean) -> TerminalProgress = { TerminalProgress(enabled = it) }) :
    CoreSuspendingCliktCommand(name = "diff") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("diff", default = "current platform, else the first")
    private val types: List<String> by option(
        "-t",
        "--type",
        metavar = "TYPE",
        help = "What to compare, repeatable: size, metadata, history, layers, packages, files, all, or file=PATH for a " +
            "unified diff of one file (default: size, metadata and packages)",
    ).multiple()
    private val sort: DiffSort by option("--sort", help = "Order of the file changes").choice(DiffSort.entries.associateBy { it.id })
        .default(DiffSort.NAME, defaultForHelp = "name")
    private val limit: Int by option(
        "--limit",
        metavar = "N",
        help = "Rows per section; in the file tree, entries per directory. 0 for all",
    ).int().default(DEFAULT_DIFF_ROWS)
    private val depth: Int by option(
        "--depth",
        metavar = "N",
        help = "Levels of the file tree drawn, deeper changes are summed into the directory at the cap; 0 for all",
    ).int().default(0, defaultForHelp = "all")
    private val jsonOutput: Boolean by option("--json", help = "Print the differences as JSON").flag()
    private val parallelism: Int by option("-j", "--parallelism", help = "Concurrent layer downloads").int().default(
        DEFAULT_PARALLELISM,
    )
    private val maxEntries: Long by option("--max-entries", hidden = true).long().default(DiveLimits.DEFAULT_MAX_ENTRIES)
    private val maxPathLength: Int by option("--max-path-length", hidden = true).int().default(DiveLimits.DEFAULT_MAX_PATH_LENGTH)
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress download progress output").flag()
    private val imageA: String by argument("IMAGE_A", help = "The image to compare from")
    private val imageB: String by argument("IMAGE_B", help = "The image to compare to")

    override fun help(context: Context): String = "Compare two images."

    override fun helpEpilog(context: Context): String = """
        ```
        Examples:
          kirc diff app:1.0 app:1.1                         Size, config, packages
          kirc diff app:1.0 app:1.1 -t files --sort size    File tree, largest changes first
          kirc diff app:1.0 app:1.1 -t files --depth 2      File tree, two levels deep
          kirc diff app:1.0 app:1.1 -t files --limit 5      At most 5 entries per directory
          kirc diff app:1.0 app:1.1 -t file=/etc/passwd     Unified diff of one file
          kirc diff app:1.0 app:1.1 -t size -t file=/a.txt  Sizes and one file
          kirc diff app:1.0 app:1.1 -t all --json           Everything, for tooling
        ```
    """.trimIndent()

    override suspend fun run() {
        val global = globalConfig()
        val effectiveJson = jsonOutput || global.json
        if (limit < 0) throw UsageError("--limit must not be negative")
        if (depth < 0) throw UsageError("--depth must not be negative")
        val selection =
            usageErrors { DiffSelection.parse(types) }.takeUnless { it.isEmpty() } ?: DiffSelection(DiffType.DEFAULT, emptyList())
        val request = DiffRequest(
            imageA = imageA,
            imageB = imageB,
            platform = platform.platforms.singleOrNull(),
            types = selection.types,
            files = selection.files,
            parallelism = parallelism,
            maxEntries = maxEntries,
            maxPathLength = maxPathLength,
            access = registryAccess(auth, tls, cache),
        )
        usageErrors { request.validate() }
        val _ = platform.selectedPlatform() // more than one platform fails before any request
        val effectiveQuiet = quiet || global.quiet || effectiveJson
        val diff = progressView(progressEnabled(effectiveQuiet)).track { usageErrors { diffImages(request, it) } }
        val report = diff.report.let { report -> report.copy(files = report.files?.sortedBy(sort)) }
        if (effectiveJson) {
            println(CliJson.encodeToString(DiffReport.serializer(), report))
        } else {
            val tree = FileTreeOptions(diff.fileTree?.let(::changedEntries), sort, depth)
            print(renderDiff(report, limit = limit, tree = tree))
        }
    }
}
