package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import de.cmdjulian.kirc.cli.service.DEFAULT_CLI_CAT_BYTES
import de.cmdjulian.kirc.cli.service.FsCatRequest
import de.cmdjulian.kirc.cli.service.FsFileOutput
import de.cmdjulian.kirc.cli.service.FsLsOutput
import de.cmdjulian.kirc.cli.service.FsLsRequest
import de.cmdjulian.kirc.cli.service.FsSort
import de.cmdjulian.kirc.cli.service.PackagesRequest
import de.cmdjulian.kirc.cli.service.filteredDocument
import de.cmdjulian.kirc.cli.service.imagePackages
import de.cmdjulian.kirc.cli.service.line
import de.cmdjulian.kirc.cli.service.listImageFiles
import de.cmdjulian.kirc.cli.service.owner
import de.cmdjulian.kirc.cli.service.readImageFile
import de.cmdjulian.kirc.cli.service.toOutput
import de.cmdjulian.kirc.cli.supplychain.sbom.compactPackageList
import de.cmdjulian.kirc.cli.supplychain.sbom.toCycloneDx
import kotlinx.serialization.json.JsonObject

/** The location table of the commands that read an image's content (registry, `oci:`, archive, `docker-daemon:`). */
internal const val CONTENT_LOCATIONS_EPILOG: String = """
|**Locations:**
|
|| Prefix / Syntax | Target | Example |
||---|---|---|
|| (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
|| ./dir / oci: | Local OCI image layout directory | oci:./alpine-layout |
|| *.tar / archive: | Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst) | alpine.tar.gz |
|| docker-daemon: | Local Docker daemon | docker-daemon:alpine:3.21 |
"""

/** The help of `--layer`. */
internal const val LAYER_HELP: String =
    "Read one layer only: N counts from 1 (the base layer, as inspect lists them), -N from the top (-1 is the top layer), " +
        "or a layer digest (prefix). Default: the final filesystem"

/**
 * `kirc analyze`: what the layers of an image hold, read without pulling or running it. Each subcommand is one output
 * with only its own options: `packages` (detected, never an attached SBOM: that is `kirc artifact sbom`), `files` (a
 * tree or a glob) and `file` (one file's bytes).
 */
internal class AnalyzeCommand : CoreSuspendingCliktCommand(name = "analyze") {
    init {
        subcommands(AnalyzePackagesCommand(), AnalyzeFilesCommand(), AnalyzeFileCommand())
    }

    override fun help(context: Context): String = "Show the packages and files in an image's layers."

    override fun helpEpilog(context: Context): String = """
        ```
        Examples:
          kirc analyze packages debian:12                     Installed packages
          kirc analyze packages debian:12 openssl             Packages named like openssl
          kirc analyze files debian:12 /etc --depth 1         One directory level
          kirc analyze files debian:12 '**/*.conf'            Paths matching a glob
          kirc analyze file debian:12 /etc/os-release         Print one file
        ```
    """.trimIndent()

    override suspend fun run() = Unit
}

/** `kirc analyze packages IMAGE [NAME]`: the packages detected in the layers (or one layer). */
private class AnalyzePackagesCommand : CoreSuspendingCliktCommand(name = "packages") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("analyze")
    private val layer: String? by option("--layer", help = "$LAYER_HELP; only what that layer installed")
    private val format: String? by option(
        "--format",
        help = "table (default): a rich table; plain: one line per package; cyclonedx: a CycloneDX SBOM",
    ).choice("table", "plain", "cyclonedx")
    private val jsonOutput: Boolean by option("--json", help = "Output the packages as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to analyze")
    private val packageName: String? by argument(
        "NAME",
        help = "Only the packages named like this (exact names first, then names containing it), e.g. openssl",
    ).optional()

    override fun help(context: Context): String = "List the packages installed in an image's layers."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val json = jsonOutput || globalConfig().json
        if (json && format != null && format != "table") throw UsageError("--json and --format $format exclude each other")
        val _ = platform.selectedPlatform()
        val request = PackagesRequest(image, platform.platforms.singleOrNull(), registryAccess(auth, tls, cache), packageName, layer)
        val silent = json || (format ?: "table") != "table"
        val result = progressView(silent = silent).track { usageErrors { imagePackages(request, it) } }
        val document = filteredDocument(result.document, result.search)
        when {
            format == "cyclonedx" -> println(CliJson.encodeToString(JsonObject.serializer(), toCycloneDx(document, CliVersion.VERSION)))

            json -> println(CliJson.encodeToString(JsonObject.serializer(), sbomJson(result)))

            format == "plain" -> {
                print(sanitizeForTerminal(compactPackageList(document), keepNewlines = true))
                if (result.search != null && document.packages.isEmpty()) System.err.println("no package named like '$packageName'")
            }

            else -> print(renderPackages(result, document))
        }
    }
}

/** `kirc analyze files IMAGE [PATH]`: a directory as a tree, or the paths matching a glob. */
private class AnalyzeFilesCommand : CoreSuspendingCliktCommand(name = "files") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("analyze")
    private val layer: String? by option("--layer", help = "$LAYER_HELP; what that layer adds")
    private val depth: Int by option("--depth", metavar = "N", help = "Expand directories N levels deep, 0 for all")
        .int()
        .restrictTo(min = 0)
        .default(0)
    private val sort: String? by option("--sort", help = "Order by name (default) or by size, largest first")
        .choice("name", "size")
    private val limit: Int by option("--limit", metavar = "N", help = "List at most N paths, 0 for all")
        .int()
        .restrictTo(min = 0)
        .default(0)
    private val format: String? by option("--format", help = "table (default): a rich table; plain: one line per path")
        .choice("table", "plain")
    private val jsonOutput: Boolean by option("--json", help = "Output the paths as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to analyze")
    private val path: String? by argument(
        "PATH",
        help = "A directory, listed as a tree (default: /), or a glob with * (within a directory), ** (any depth) and ?, " +
            "e.g. '/etc/**/*.conf'; a glob without / matches file names anywhere",
    ).optional()

    override fun help(context: Context): String = "List the files in an image's layers."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val json = jsonOutput || globalConfig().json
        if (json && format == "plain") throw UsageError("--json and --format plain exclude each other")
        val _ = platform.selectedPlatform()
        val request = FsLsRequest(
            image = image,
            glob = path,
            layer = layer,
            limit = limit,
            platform = platform.platforms.singleOrNull(),
            access = registryAccess(auth, tls, cache),
            sort = if (sort == "size") FsSort.SIZE else FsSort.NAME,
            depth = depth,
        )
        val output = progressView(silent = json || format == "plain").track { usageErrors { listImageFiles(request, it) } }
        when {
            json -> println(CliJson.encodeToString(FsLsOutput.serializer(), output))

            format == "plain" -> {
                val width = output.entries.maxOfOrNull { it.size.toString().length } ?: 0
                val ownerWidth = output.entries.maxOfOrNull { it.owner().length } ?: 0
                output.entries.forEach { println(sanitizeForTerminal(it.line(width, ownerWidth))) }
                if (output.entries.isEmpty()) System.err.println("no paths match ${sanitizeForTerminal(output.glob)}")
                if (output.truncated) System.err.println("more paths match; showing the first ${output.entries.size} (raise --limit)")
            }

            else -> print(renderFiles(output))
        }
    }
}

/** `kirc analyze file IMAGE PATH`: one file byte for byte, or as JSON with where it came from. */
private class AnalyzeFileCommand : CoreSuspendingCliktCommand(name = "file") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("analyze")
    private val layer: String? by option("--layer", help = "$LAYER_HELP; the file as that layer wrote it")
    private val maxBytes: Int by option("--max-bytes", help = "Fail for files larger than this (read into memory)")
        .int()
        .restrictTo(min = 0)
        .default(DEFAULT_CLI_CAT_BYTES)
    private val jsonOutput: Boolean by option(
        "--json",
        help = "Output the file with its mode, size and layer as JSON (text as is, binary base64)",
    ).flag()
    private val image: String by argument("IMAGE", help = "Image to read from")
    private val path: String by argument("PATH", help = "The file, e.g. /etc/os-release; symlinks are followed")

    override fun help(context: Context): String = "Print one file of an image."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val json = jsonOutput || globalConfig().json
        val _ = platform.selectedPlatform()
        val request = FsCatRequest(image, path, layer, maxBytes, platform.platforms.singleOrNull(), registryAccess(auth, tls, cache))
        val result = progressView(silent = json).track { usageErrors { readImageFile(request, it) } }
        if (result.truncated) {
            throw CliExecutionError("${result.path} has ${result.size} bytes, more than --max-bytes $maxBytes")
        }
        if (json) {
            println(CliJson.encodeToString(FsFileOutput.serializer(), result.toOutput()))
            return
        }
        System.out.write(result.bytes)
        System.out.flush()
    }
}
