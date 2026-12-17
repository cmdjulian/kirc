package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.ProvenanceRequest
import de.cmdjulian.kirc.cli.service.ProvenanceSummary
import de.cmdjulian.kirc.cli.service.imageProvenance
import de.cmdjulian.kirc.cli.supplychain.osv.CompactJson
import kotlinx.serialization.json.JsonElement

/** `kirc artifact provenance`: how an image was built, from its SLSA provenance. */
internal class ProvenanceCommand : CoreSuspendingCliktCommand(name = "provenance") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("provenance")
    private val noCheckBase: Boolean by option(
        "--no-check-base",
        help = "Do not check whether the base images' tags still point to the digests the image was built from",
    ).flag()
    private val jsonOutput: Boolean by option("--json", help = "Output the provenance summary as JSON").flag()
    private val plain: Boolean by option("--plain", help = "Output plain `key: value` lines, then the build args and materials").flag()
    private val image: String by argument("IMAGE", help = "Image to show the provenance of")

    override fun help(context: Context): String = "Show how an image was built (SLSA provenance)."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        val config = loadConfig()
        val request =
            ProvenanceRequest(
                image,
                platform.resolvedPlatform(config),
                registryAccess(auth, tls, cache, config),
                checkBase = !noCheckBase,
            )
        val json = jsonOutput || globalConfig().json
        if (json && plain) throw UsageError("--json and --plain exclude each other")
        val summary = progressView(silent = json || plain).track { usageErrors { imageProvenance(request, it) } }
        if (json) {
            // compact: the fields a provenance does not record are left out, not printed as null
            val json = CompactJson.encodeToJsonElement(ProvenanceSummary.serializer(), summary)
            println(CliJson.encodeToString(JsonElement.serializer(), json))
            return
        }
        if (plain) provenanceLines(summary).forEach { println(sanitizeForTerminal(it)) } else print(renderProvenance(summary))
    }
}
