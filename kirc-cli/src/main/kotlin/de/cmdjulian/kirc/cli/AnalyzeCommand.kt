package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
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
import de.cmdjulian.kirc.cli.service.FsLsOutput
import de.cmdjulian.kirc.cli.service.FsLsRequest
import de.cmdjulian.kirc.cli.service.FsSort
import de.cmdjulian.kirc.cli.service.PackagesRequest
import de.cmdjulian.kirc.cli.service.filteredDocument
import de.cmdjulian.kirc.cli.service.imagePackages
import de.cmdjulian.kirc.cli.service.line
import de.cmdjulian.kirc.cli.service.listImageFiles
import de.cmdjulian.kirc.cli.service.readImageFile
import de.cmdjulian.kirc.cli.supplychain.imagefs.DEFAULT_MAX_FIND_RESULTS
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
 * `kirc analyze`: what the layers of an image hold, read without pulling or running it. `-t packages` (the default)
 * detects the installed packages, `-t files` lists paths, `--file` prints one file. An attached SBOM is never read:
 * that is `kirc sbom`.
 */
internal class AnalyzeCommand : CoreSuspendingCliktCommand(name = "analyze") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("analyze")
    private val type: String? by option(
        "-t",
        "--type",
        help = "packages: the packages installed in the layers (default); files: the paths of the filesystem",
    ).choice("packages", "files")
    private val file: String? by option(
        "--file",
        help = "Print this file byte for byte instead, e.g. /etc/os-release; symlinks are followed",
    )
    private val layer: String? by option("--layer", help = "$LAYER_HELP (files and --file)")
    private val packageName: String? by option(
        "--package",
        help = "Only the packages named like this (exact names first, then names containing it), e.g. openssl",
    )
    private val format: String? by option(
        "--format",
        help = "table (default): a rich table; plain: one line per package or path; cyclonedx: a CycloneDX SBOM (packages)",
    ).choice("table", "plain", "cyclonedx")
    private val sort: String? by option("--sort", help = "Order the paths by name (default) or by size, largest first")
        .choice("name", "size")
    private val limit: Int by option("--limit", help = "List at most this many paths, 0 lists all")
        .int()
        .restrictTo(min = 0)
        .default(DEFAULT_MAX_FIND_RESULTS)
    private val maxBytes: Int by option("--max-bytes", help = "With --file: fail for files larger than this (read into memory)")
        .int()
        .restrictTo(min = 0)
        .default(DEFAULT_CLI_CAT_BYTES)
    private val jsonOutput: Boolean by option("--json", help = "Output the packages or paths as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to analyze")
    private val glob: String? by argument(
        "GLOB",
        help = "files: the paths to list, a directory (default: /) or a glob with * (within a directory), ** (any depth) " +
            "and ?, e.g. '/etc/**/*.conf'; a glob without / matches file names anywhere",
    ).optional()

    override fun help(context: Context): String = "Show the packages and files in an image's layers."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val json = jsonOutput || globalConfig().json
        validate(json)
        val _ = platform.selectedPlatform()
        val path = file
        when {
            path != null -> printFile(path)
            type == "files" -> listFiles(json)
            else -> listPackages(json)
        }
    }

    /** Rejects the options that do not go together, before anything is read. */
    private fun validate(json: Boolean) {
        val chosenType = type
        if (file != null) {
            val excluded = listOfNotNull(
                "-t/--type".takeIf { chosenType != null },
                "GLOB".takeIf { glob != null },
                "--format".takeIf { format != null },
                "--package".takeIf { packageName != null },
                "--sort".takeIf { sort != null },
                "--json".takeIf { jsonOutput },
            )
            if (excluded.isNotEmpty()) throw UsageError("--file prints one file; it excludes ${excluded.joinToString(", ")}")
            return
        }
        if (json && format != null && format != "table") throw UsageError("--json and --format $format exclude each other")
        if (chosenType == "files") {
            if (packageName != null) throw UsageError("--package filters packages, not files (use a GLOB)")
            if (format == "cyclonedx") throw UsageError("--format cyclonedx is an SBOM of the packages, not of files")
        } else {
            val excluded = listOfNotNull(
                "GLOB".takeIf { glob != null },
                "--layer".takeIf { layer != null },
                "--sort".takeIf { sort != null },
            )
            if (excluded.isNotEmpty()) throw UsageError("${excluded.joinToString(", ")} list files; add -t files")
        }
    }

    private suspend fun listPackages(json: Boolean) {
        val request = PackagesRequest(image, platform.platforms.singleOrNull(), registryAccess(auth, tls), packageName)
        val spinner = StepSpinner(enabled = !json && format != "cyclonedx" && !globalConfig().quiet && isStderrTerminal())
        val result = spinner.track { usageErrors { imagePackages(request, it) } }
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

    private suspend fun listFiles(json: Boolean) {
        val request = FsLsRequest(
            image = image,
            glob = glob,
            layer = layer,
            limit = limit,
            platform = platform.platforms.singleOrNull(),
            access = registryAccess(auth, tls),
            sort = if (sort == "size") FsSort.SIZE else FsSort.NAME,
        )
        val output = usageErrors { listImageFiles(request) }
        when {
            json -> println(CliJson.encodeToString(FsLsOutput.serializer(), output))

            format == "plain" -> {
                val width = output.entries.maxOfOrNull { it.size.toString().length } ?: 0
                output.entries.forEach { println(sanitizeForTerminal(it.line(width))) }
                if (output.entries.isEmpty()) System.err.println("no paths match ${sanitizeForTerminal(output.glob)}")
                if (output.truncated) System.err.println("more paths match; showing the first ${output.entries.size} (raise --limit)")
            }

            else -> print(renderFiles(output))
        }
    }

    private suspend fun printFile(path: String) {
        val request = FsCatRequest(image, path, layer, maxBytes, platform.platforms.singleOrNull(), registryAccess(auth, tls))
        val result = usageErrors { readImageFile(request) }
        if (result.truncated) {
            throw CliExecutionError("${result.path} has ${result.size} bytes, more than --max-bytes $maxBytes")
        }
        System.out.write(result.bytes)
        System.out.flush()
    }
}
