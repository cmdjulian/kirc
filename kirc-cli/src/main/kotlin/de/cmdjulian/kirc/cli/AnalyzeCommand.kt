package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import de.cmdjulian.kirc.cli.service.AnalyzeType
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
import de.cmdjulian.kirc.cli.service.owner
import de.cmdjulian.kirc.cli.service.readImageFile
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
 * detects the installed packages, `-t files[=PATH]` lists the paths as a tree, `-t file=PATH` prints one file. An
 * attached SBOM is never read: that is `kirc sbom`.
 */
internal class AnalyzeCommand : CoreSuspendingCliktCommand(name = "analyze") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("analyze")
    private val type: String? by option(
        "-t",
        "--type",
        metavar = "TYPE",
        help = "packages[=NAME]: the installed packages, those named like NAME (default); files[=PATH]: the paths below a " +
            "directory (default /) or matching a glob (*, ** and ?); file=PATH: print this file, symlinks followed",
    )
    private val layer: String? by option("--layer", help = "$LAYER_HELP (files and file)")
    private val format: String? by option(
        "--format",
        help = "table (default): a rich table; plain: one line per package or path; cyclonedx: a CycloneDX SBOM (packages)",
    ).choice("table", "plain", "cyclonedx")
    private val depth: Int by option("--depth", metavar = "N", help = "files: expand directories N levels deep, 0 for all")
        .int()
        .restrictTo(min = 0)
        .default(0)
    private val sort: String? by option("--sort", help = "files: order by name (default) or by size, largest first")
        .choice("name", "size")
    private val limit: Int by option("--limit", metavar = "N", help = "files: list at most N paths, 0 for all")
        .int()
        .restrictTo(min = 0)
        .default(0)
    private val maxBytes: Int by option("--max-bytes", help = "file: fail for files larger than this (read into memory)")
        .int()
        .restrictTo(min = 0)
        .default(DEFAULT_CLI_CAT_BYTES)
    private val jsonOutput: Boolean by option("--json", help = "Output the packages or paths as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to analyze")

    override fun help(context: Context): String = "Show the packages and files in an image's layers."

    override fun helpEpilog(context: Context): String = """
        ```
        Examples:
          kirc analyze debian:12                               Installed packages
          kirc analyze debian:12 -t packages=openssl           Packages named like openssl
          kirc analyze debian:12 -t files=/etc --depth 1       One directory level
          kirc analyze debian:12 -t files='**/*.conf'          Paths matching a glob
          kirc analyze debian:12 -t file=/etc/os-release       Print one file
        ```
    """.trimIndent() + "\n\n" + CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val json = jsonOutput || globalConfig().json
        val selected = usageErrors { AnalyzeType.parse(type) }
        validate(selected, json)
        val _ = platform.selectedPlatform()
        when (selected) {
            is AnalyzeType.File -> printFile(selected.path)
            is AnalyzeType.Files -> listFiles(selected.path, json)
            is AnalyzeType.Packages -> listPackages(selected.name, json)
        }
    }

    /** Rejects the options the selected type has no use for, before anything is read. */
    private fun validate(selected: AnalyzeType, json: Boolean) {
        if (json && format != null && format != "table") throw UsageError("--json and --format $format exclude each other")
        val unused = listOfNotNull(
            "--layer".takeIf { layer != null && selected is AnalyzeType.Packages },
            "--format".takeIf { format != null && selected is AnalyzeType.File },
            "--format cyclonedx".takeIf { format == "cyclonedx" && selected is AnalyzeType.Files },
            "--json".takeIf { jsonOutput && selected is AnalyzeType.File },
            "--depth".takeIf { depth != 0 && selected !is AnalyzeType.Files },
            "--sort".takeIf { sort != null && selected !is AnalyzeType.Files },
            "--limit".takeIf { limit != 0 && selected !is AnalyzeType.Files },
        )
        if (unused.isNotEmpty()) {
            val name = when (selected) {
                is AnalyzeType.File -> "file"
                is AnalyzeType.Files -> "files"
                is AnalyzeType.Packages -> "packages"
            }
            throw UsageError("${unused.joinToString(", ")} cannot be used with -t $name")
        }
    }

    private suspend fun listPackages(packageName: String?, json: Boolean) {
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

    private suspend fun listFiles(path: String?, json: Boolean) {
        val request = FsLsRequest(
            image = image,
            glob = path,
            layer = layer,
            limit = limit,
            platform = platform.platforms.singleOrNull(),
            access = registryAccess(auth, tls),
            sort = if (sort == "size") FsSort.SIZE else FsSort.NAME,
            depth = depth,
        )
        val output = usageErrors { listImageFiles(request) }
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
