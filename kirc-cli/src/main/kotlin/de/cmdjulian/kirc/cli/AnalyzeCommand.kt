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
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.service.readImageFile
import de.cmdjulian.kirc.cli.service.toOutput
import de.cmdjulian.kirc.cli.supplychain.sbom.compactPackageList
import de.cmdjulian.kirc.cli.supplychain.sbom.toCycloneDx
import kotlinx.serialization.json.JsonObject

/** The help of `--plain` of the commands that list packages. */
internal const val PLAIN_PACKAGES_HELP: String = "Output one line per package: type, name, version, (vendor variant), location; " +
    "the same as --format plain"

/**
 * The output format of a command with both `--plain` and `--format` (`--plain` is `--format plain`, the spelling the
 * other commands use): [format], `plain` for [plain], or a usage error when they name different formats.
 */
internal fun plainFormat(plain: Boolean, format: String?): String? {
    if (!plain) return format
    if (format != null && format != "plain") throw UsageError("--plain and --format $format exclude each other")
    return "plain"
}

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
        registerQuietOption()
    }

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
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("analyze")
    private val layer: String? by option("--layer", help = "$LAYER_HELP; only what that layer installed")
    private val formatOption: String? by option(
        "--format",
        help = "table (default): a rich table; plain: one line per package (as --plain); cyclonedx: a CycloneDX SBOM",
    ).choice("table", "plain", "cyclonedx")
    private val plain: Boolean by option("--plain", help = PLAIN_PACKAGES_HELP).flag()
    private val jsonOutput: Boolean by option("--json", help = "Output the packages as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to analyze")
    private val packageName: String? by argument(
        "NAME",
        help = "Only the packages named like this (exact names first, then names containing it), e.g. openssl",
    ).optional()

    override fun help(context: Context): String = "List the packages installed in an image's layers."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        val config = loadConfig()
        val json = jsonOutput || globalConfig().json
        val format = plainFormat(plain, formatOption)
        if (json && format != null && format != "table") throw UsageError("--json and --format $format exclude each other")
        val request =
            PackagesRequest(image, platform.resolvedPlatform(config), registryAccess(auth, tls, cache, config), packageName, layer)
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
    init {
        registerQuietOption()
    }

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
    private val limit: Int by option(
        "--limit",
        metavar = "N",
        help = "In a directory tree, list at most N entries per directory (the rest as '… K more'); of a glob, at most N paths. 0 for all",
    )
        .int()
        .restrictTo(min = 0)
        .default(0)
    private val formatOption: String? by option("--format", help = "table (default): a rich table; plain: one line per path (as --plain)")
        .choice("table", "plain")
    private val plain: Boolean by option("--plain", help = "Output one line per path: mode, owner, size, path").flag()
    private val jsonOutput: Boolean by option("--json", help = "Output the paths as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to analyze")
    private val path: String? by argument(
        "PATH",
        help = "A directory, listed as a tree (default: /), or a glob with * (within a directory), ** (any depth) and ?, " +
            "e.g. '/etc/**/*.conf'; a glob without / matches file names anywhere",
    ).optional()

    override fun help(context: Context): String = "List the files in an image's layers."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        val config = loadConfig()
        val json = jsonOutput || globalConfig().json
        val format = plainFormat(plain, formatOption)
        if (json && format == "plain") throw UsageError("--json and --plain exclude each other")
        val request = FsLsRequest(
            image = image,
            glob = path,
            layer = layer,
            limit = limit,
            platform = platform.resolvedPlatform(config),
            access = registryAccess(auth, tls, cache, config),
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
                if (output.omitted.isNotEmpty()) {
                    val more = output.omitted.sumOf { it.count }
                    val directories = plural(output.omitted.size, "directory", "directories")
                    System.err.println(
                        "${plural(more, "more entry", "more entries")} in $directories not listed (raise --limit, 0 lists all)",
                    )
                } else if (output.truncated) {
                    System.err.println("more paths match; showing the first ${output.entries.size} of ${output.total} (raise --limit)")
                }
            }

            else -> print(renderFiles(output))
        }
    }
}

/** `kirc analyze file IMAGE PATH`: one file byte for byte, or as JSON with where it came from. */
private class AnalyzeFileCommand : CoreSuspendingCliktCommand(name = "file") {
    init {
        registerQuietOption()
    }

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

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        val config = loadConfig()
        val json = jsonOutput || globalConfig().json
        val request =
            FsCatRequest(image, path, layer, maxBytes, platform.resolvedPlatform(config), registryAccess(auth, tls, cache, config))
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
