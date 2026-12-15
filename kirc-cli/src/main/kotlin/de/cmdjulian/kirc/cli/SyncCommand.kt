package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.cli.service.SyncRequest
import de.cmdjulian.kirc.cli.service.SyncTransport
import de.cmdjulian.kirc.cli.service.syncRepository
import java.nio.file.Path

internal class SyncCommand : CoreSuspendingCliktCommand(name = "sync") {
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val srcTls by TlsOptions("src-")
    private val destTls by TlsOptions("dest-")
    private val platform by PlatformOptions()
    private val authfile: Path? by option("--authfile", help = "Path to Docker/containers auth file").path()

    @Suppress("unused") // only docker is supported; the option stays for skopeo's `--src docker`
    private val srcTransport: String by option("--src", help = "Source transport (docker)").choice("docker").default("docker")
    private val destTransportOption: String? by option(
        "--dest",
        help = "Destination transport (docker, oci); default: oci for an oci: destination, docker otherwise",
    ).choice("docker", "oci")
    private val all: Boolean by option("-a", "--all", help = "Copy all architectures").flag()
    private val includeReferrers: Boolean by option(
        "--include-referrers",
        help = "Sync OCI 1.1 referrers (attestations, SBOMs, signatures); --dest docker only",
    ).flag()
    private val tagRegexRaw: String? by option("--tag-regex", help = "Only sync tags matching this regular expression")
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum parallel blob transfers",
    ).int().default(DEFAULT_PARALLELISM)
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be copied without copying").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val sourceRaw: String by argument("SOURCE", help = "Source repository, without a tag or digest (all its tags are synced)")
    private val destinationRaw: String by argument("DESTINATION", help = "Destination repository or directory")

    override fun help(context: Context): String =
        "Mirror all tags of a repository from SOURCE to DESTINATION (unlike 'copy', which transfers one image)."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (selected via --src / --dest):
        |
        || Transport | Side | Target | Example |
        ||---|---|---|---|
        || docker | src, dest | Remote OCI/Docker repository | ghcr.io/org/alpine |
        || oci | dest | Local directory (one OCI layout per tag), also picked by an `oci:` prefix | oci:/tmp/alpine-mirror |
    """.trimMargin()

    override suspend fun run() {
        val isJson = json || globalConfig().json
        val effectiveQuiet = quiet || globalConfig().quiet || isJson
        val request = SyncRequest(
            source = sourceRaw,
            destination = destinationRaw,
            transport = destTransportOption?.let { id -> SyncTransport.entries.first { it.id == id } },
            tagRegex = tagRegexRaw,
            platforms = platform.platforms,
            all = all,
            includeReferrers = includeReferrers,
            parallelism = parallelism,
            srcAccess = registryAccess(srcAuth, srcTls),
            destAccess = registryAccess(destAuth, destTls),
            authfile = authfile,
            dryRun = dryRun,
        )
        val receipt = ProgressRenderer(effectiveQuiet).use { renderer -> usageErrors { syncRepository(request, renderer) } }
        if (isJson) {
            println(CliJson.encodeToString(SyncOutput.serializer(), receipt))
        } else if (receipt.dryRun) {
            receipt.tags.forEach { println("DRY-RUN: would sync ${it.source} -> ${it.destination}") }
        }
    }
}
