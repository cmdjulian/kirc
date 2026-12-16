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
        help = "Print the report instead of opening the explorer (the default when stdout is no terminal)",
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
            else -> print(renderDiff(diff.report))
        }
    }
}
