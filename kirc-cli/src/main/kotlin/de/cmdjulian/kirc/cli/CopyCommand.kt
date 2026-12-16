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
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.cli.service.ArchiveFormatOption
import de.cmdjulian.kirc.cli.service.CompressionOption
import de.cmdjulian.kirc.cli.service.CopyOperation
import de.cmdjulian.kirc.cli.service.CopyRequest
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import java.nio.file.Path

/** `kirc copy`; [connectDaemon] opens the Docker daemon connection (`DOCKER_HOST`), a fake daemon in tests. */
internal class CopyCommand(private val connectDaemon: () -> SuspendingDockerDaemon = { SuspendingDockerDaemon.connect() }) :
    CoreSuspendingCliktCommand(name = "copy") {
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val srcTls by TlsOptions("src-")
    private val destTls by TlsOptions("dest-")
    private val cache by CacheOptions()
    private val cacheRegistryCopy: Boolean by option(
        "--cache",
        help = "Also add the blobs of a registry to registry copy to the blob cache (a local destination always does)",
    ).flag()
    private val platform by PlatformOptions()
    private val authfile: Path? by option("--authfile", help = "Path to Docker/containers auth file").path()
    private val all: Boolean by option("-a", "--all", help = "Copy all architectures of a multi-platform index").flag()
    private val includeReferrers: Boolean by option(
        "--include-referrers",
        help = "Copy OCI 1.1 referrers (attestations, SBOMs, signatures); registry to registry only",
    ).flag()
    private val format: String? by option(
        "-f",
        "--format",
        help = "Archive format (docker, oci, legacy)",
    ).choice(
        "docker",
        "oci",
        "legacy",
    )
    private val destCompress: Boolean by option(
        "--dest-compress",
        help = "Compress the destination archive with gzip (like a .tar.gz name), not its layers",
    ).flag()
    private val destCompressFormat: String? by option(
        "--dest-compress-format",
        help = "Compression format for destination archive (gzip, zstd); default: by file name, see below",
    ).choice("gzip", "zstd")
    private val verifyDiffIds: Boolean by option(
        "--verify-diff-ids",
        help = "Before pushing a source archive, check every compressed layer against the diff id in its config " +
            "(decompresses each layer once more; off by default, like skopeo)",
    ).flag()
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum parallel blob transfers",
    ).int().default(DEFAULT_PARALLELISM)
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be copied without copying").flag()
    private val sourceRaw: String by argument("SOURCE", help = "Source image location")
    private val destinationRaw: String by argument("DESTINATION", help = "Destination image location")

    override fun help(context: Context): String = "Copy an image between registries, archives, layouts and daemons."

    override fun helpEpilog(context: Context): String = """
        |**Locations** (unprefixed paths and registry references are auto-detected):
        |
        || Prefix / Syntax | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || ./dir / oci: | Local OCI image layout directory (oci:path:tag or oci:path:full/name:tag) | ./alpine-layout |
        || dir: | Plain directory (manifest.json + blobs) | dir:/tmp/alpine-dir |
        || *.tar / archive: | Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst, or - for stdio) | alpine.tar.gz |
        || docker-archive: / oci-archive: | Image archive in docker / oci format (like archive: with -f) | oci-archive:alpine.tar |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
        |
        |**Formats (`-f` / `--format`)**:
        |- `docker`: Docker 25+ archive (OCI layout + manifest.json, default)
        |- `oci`: Plain OCI layout archive (no manifest.json)
        |- `legacy`: Pre-Docker 25 archive (manifest.json + layer.tar, no index)
        |
        |**Compression** of an archive destination: `--dest-compress-format`, otherwise by file name (`.tar.gz` / `.tgz`:
        |gzip, `.tar.zst` / `.tar.zstd` / `.tzst`: zstd, `.tar`: none). A source archive's compression is detected.
        |
        |**Piping (`-`)**:
        |Use `-` (or `archive:-`) to stream uncompressed tar over stdout/stdin (progress stays on stderr).
        |Pipe stdout into `gzip` / `zstd` to compress in the pipeline; on stdin, tar/gzip/zstd is auto-detected.
        |
        |**Blob cache**: a registry source reads the blobs kirc has cached (`kirc cache ls`) instead of downloading them.
        |A copy to a local destination adds the downloaded blobs, a registry to registry copy only with `--cache`;
        |`--no-cache` does neither. Manifests always come from the registry.
    """.trimMargin()

    override suspend fun run() {
        if (cacheRegistryCopy && cache.noCache) throw UsageError("--cache and --no-cache exclude each other")
        val isJson = json || globalConfig().json
        val effectiveQuiet = quiet || globalConfig().quiet || isJson
        val request = CopyRequest(
            source = sourceRaw,
            destination = destinationRaw,
            srcAccess = registryAccess(srcAuth, srcTls),
            destAccess = registryAccess(destAuth, destTls),
            authfile = authfile,
            cache = cache.cache(),
            cacheRegistryCopy = cacheRegistryCopy,
            platforms = platform.platforms,
            all = all,
            includeReferrers = includeReferrers,
            format = format?.let { id -> ArchiveFormatOption.entries.first { it.id == id } },
            destCompress = destCompress,
            destCompressFormat = destCompressFormat?.let { id -> CompressionOption.entries.first { it.id == id } },
            verifyDiffIds = verifyDiffIds,
            parallelism = parallelism,
            dryRun = dryRun,
            jsonReceipt = isJson,
        )
        val operation = CopyOperation(connectDaemon)
        val prepared = usageErrors { operation.prepare(request) }
        if (dryRun) {
            if (isJson) {
                println(CliJson.encodeToString(CopyOutput.serializer(), prepared.dryRunReceipt))
            } else {
                println("DRY-RUN: would copy ${prepared.sourceName} -> ${prepared.destinationName}")
            }
            return
        }
        val receipt = progressView(silent = effectiveQuiet, report = isJson).track { usageErrors { operation.run(prepared, it) } }
        if (isJson) {
            println(CliJson.encodeToString(CopyOutput.serializer(), receipt))
        }
    }
}
