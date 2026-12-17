package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.InspectMode
import de.cmdjulian.kirc.cli.service.InspectRequest
import de.cmdjulian.kirc.cli.service.InspectResult
import de.cmdjulian.kirc.cli.service.inspectImage

internal class InspectCommand : CoreSuspendingCliktCommand(name = "inspect") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("inspect")
    private val jsonOutput: Boolean by option("--json", help = "Output Skopeo-compatible JSON").flag()
    private val plain: Boolean by option("--plain", help = "Output plain key-value lines").flag()
    private val raw: Boolean by option(
        "--raw",
        help = "Output the raw JSON of the manifest the image points to (the index of a multi-platform image; with --platform, " +
            "that platform's manifest)",
    ).flag()
    private val configOnly: Boolean by option("--config", help = "Output raw image configuration JSON").flag()
    private val digestOnly: Boolean by option(
        "--digest",
        help = "Print only the digest of the manifest the image points to (the index of a multi-platform image)",
    ).flag()
    private val referrersOnly: Boolean by option(
        "--referrers",
        help = "List the OCI 1.1 referrers (signatures, SBOMs, attached artifacts) of the manifest as JSON",
    ).flag()
    private val noTags: Boolean by option("-n", "--no-tags", help = "Do not list repository tags").flag()
    private val uncompressedSize: Boolean by option(
        "--uncompressed-size",
        help = "Estimate each layer's uncompressed size from a few bytes of its blob (gzip trailer, zstd header), " +
            "without downloading layers; for the exact size use dive",
    ).flag()
    private val wide: Boolean by option("--wide", help = "Print long layer commands in full instead of cutting them after 3 lines")
        .flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to inspect")

    override fun help(context: Context): String = "Show an image's manifest, config, layers and attestations."

    override fun helpEpilog(context: Context): String = """
        |**Locations:**
        |
        || Prefix / Syntax | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || *.tar / archive: | Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst, or - for stdin) | alpine.tar.gz |
    """.trimMargin()

    override suspend fun run() {
        val effectiveJson = jsonOutput || globalConfig().json
        if (listOf(effectiveJson, plain, raw, configOnly, digestOnly, referrersOnly).count { it } > 1) {
            throw UsageError("--json, --plain, --raw, --config, --digest, and --referrers exclude each other")
        }
        val _ = platform.selectedPlatform() // more than one platform fails before any request
        val mode = when {
            digestOnly -> InspectMode.DIGEST
            raw -> InspectMode.RAW
            configOnly -> InspectMode.CONFIG
            referrersOnly -> InspectMode.REFERRERS
            effectiveJson -> InspectMode.SUMMARY
            else -> InspectMode.VIEW
        }
        if (uncompressedSize && mode != InspectMode.VIEW) {
            throw UsageError("--uncompressed-size works with the default and --plain output only")
        }
        val request = InspectRequest(
            targetRaw,
            mode,
            platform.platforms.singleOrNull(),
            noTags,
            registryAccess(auth, tls, cache),
            uncompressedSize = uncompressedSize,
        )
        val progress = progressView(silent = mode != InspectMode.VIEW || plain)
        when (val result = progress.track { usageErrors { inspectImage(request, it) } }) {
            is InspectResult.Summary -> println(CliJson.encodeToString(InspectOutput.serializer(), result.output))
            is InspectResult.DigestOnly -> println(result.digest)
            is InspectResult.RawManifest -> println(result.json)
            is InspectResult.RawConfig -> println(result.json)
            is InspectResult.Referrers -> println(CliJson.encodeToString(ReferrersOutput.serializer(), result.output))
            is InspectResult.View -> if (plain) CliTables.renderInspectPlain(result.data) else CliTables.renderInspect(result.data, wide)
        }
    }
}
