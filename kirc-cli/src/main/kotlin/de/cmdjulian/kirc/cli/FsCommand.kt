package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import de.cmdjulian.kirc.cli.service.DEFAULT_CLI_CAT_BYTES
import de.cmdjulian.kirc.cli.service.FsCatRequest
import de.cmdjulian.kirc.cli.service.FsLsOutput
import de.cmdjulian.kirc.cli.service.FsLsRequest
import de.cmdjulian.kirc.cli.service.line
import de.cmdjulian.kirc.cli.service.listImageFiles
import de.cmdjulian.kirc.cli.service.readImageFile
import de.cmdjulian.kirc.cli.supplychain.imagefs.DEFAULT_MAX_FIND_RESULTS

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
private const val LAYER_HELP =
    "Read one layer only: N counts from 1 (the base layer, as inspect lists them), -N from the top (-1 is the top layer), " +
        "or a layer digest (prefix). Default: the final filesystem"

/** `kirc fs`: the filesystem of an image, read from its layers without pulling it. */
internal class FsCommand : CoreSuspendingCliktCommand(name = "fs") {
    init {
        subcommands(FsLsCommand(), FsCatCommand())
    }

    override fun help(context: Context): String =
        "Read an image's filesystem without pulling or running it: list paths (ls) and print files (cat). Layers are " +
            "read top-down and only as far as needed."

    override suspend fun run() = Unit
}

private class FsLsCommand : CoreSuspendingCliktCommand(name = "ls") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("fs ls")
    private val layer: String? by option("--layer", help = LAYER_HELP)
    private val limit: Int by option("--limit", help = "List at most this many paths").int().default(DEFAULT_MAX_FIND_RESULTS)
    private val jsonOutput: Boolean by option("--json", help = "Output the listing as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to read")
    private val glob: String? by argument(
        "GLOB",
        help = "Paths to list: a directory (default: /), or a glob with * (within a directory), ** (any depth) and ?, " +
            "e.g. '/etc/**/*.conf'; a glob without / matches file names anywhere",
    ).optional()

    override fun help(context: Context): String =
        "List the paths of an image (mode, size, path and link target), symlinked directories resolved."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val _ = platform.selectedPlatform()
        val request = FsLsRequest(image, glob, layer, limit, platform.platforms.singleOrNull(), registryAccess(auth, tls))
        val output = usageErrors { listImageFiles(request) }
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(FsLsOutput.serializer(), output))
            return
        }
        val width = output.entries.maxOfOrNull { it.size.toString().length } ?: 0
        output.entries.forEach { println(sanitizeForTerminal(it.line(width))) }
        if (output.entries.isEmpty()) System.err.println("no paths match ${sanitizeForTerminal(output.glob)}")
        if (output.truncated) System.err.println("more paths match; showing the first ${output.entries.size} (raise --limit)")
    }
}

private class FsCatCommand : CoreSuspendingCliktCommand(name = "cat") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("fs cat")
    private val layer: String? by option("--layer", help = LAYER_HELP)
    private val maxBytes: Int by option("--max-bytes", help = "Fail for files larger than this (read into memory)")
        .int()
        .default(DEFAULT_CLI_CAT_BYTES)
    private val image: String by argument("IMAGE", help = "Image to read")
    private val path: String by argument("PATH", help = "Absolute path of the file, e.g. /etc/os-release; symlinks are followed")

    override fun help(context: Context): String = "Print a file of an image to stdout, byte for byte."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val _ = platform.selectedPlatform()
        val request = FsCatRequest(image, path, layer, maxBytes, platform.platforms.singleOrNull(), registryAccess(auth, tls))
        val result = usageErrors { readImageFile(request) }
        if (result.truncated) {
            throw CliExecutionError("${result.path} has ${result.size} bytes, more than --max-bytes $maxBytes")
        }
        System.out.write(result.bytes)
        System.out.flush()
    }
}
