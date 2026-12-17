package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import de.cmdjulian.kirc.cli.service.SbomRequest
import de.cmdjulian.kirc.cli.service.SbomResult
import de.cmdjulian.kirc.cli.service.filteredDocument
import de.cmdjulian.kirc.cli.service.imageSbom
import de.cmdjulian.kirc.cli.supplychain.osv.CompactJson
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.sbom.compactPackageJson
import de.cmdjulian.kirc.cli.supplychain.sbom.compactPackageList
import de.cmdjulian.kirc.cli.supplychain.sbom.toCycloneDx
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * `kirc artifact sbom`: the SBOM attached to an image (BuildKit attestation, OCI referrer, verified cosign attestation).
 * Without one it fails and points to `kirc analyze packages`, which detects the packages from the layers.
 */
internal class SbomCommand : CoreSuspendingCliktCommand(name = "sbom") {
    private val quiet: Boolean by quietOption()
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("sbom")
    private val jsonOutput: Boolean by option("--json", help = "Output the packages as compact JSON").flag()
    private val formatOption: String? by option(
        "--format",
        help = "table (default): source, counts and a package table; plain: one line per package (as --plain); " +
            "cyclonedx: a full CycloneDX SBOM document",
    ).choice("table", "plain", "cyclonedx")
    private val plain: Boolean by option("--plain", help = "$PLAIN_PACKAGES_HELP; the first line names the SBOM's source").flag()
    private val image: String by argument("IMAGE", help = "Image whose attached SBOM to show")
    private val packageName: String? by argument(
        "NAME",
        help = "Only the packages named like this (exact names first, then names containing it), e.g. openssl",
    ).optional()

    override fun help(context: Context): String = "Show the SBOM attached to an image."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        val json = jsonOutput || globalConfig().json
        val format = plainFormat(plain, formatOption) ?: "table"
        if (json && format != "table") throw UsageError("--json and --format $format exclude each other")
        val _ = platform.selectedPlatform()
        val request = SbomRequest(image, platform.platforms.singleOrNull(), registryAccess(auth, tls, cache), packageName)
        val result = progressView(silent = json || format != "table").track { usageErrors { imageSbom(request, it) } }
        val document = filteredDocument(result.document, result.search)
        when {
            format == "cyclonedx" -> println(CliJson.encodeToString(JsonObject.serializer(), toCycloneDx(document, CliVersion.VERSION)))

            json -> println(CliJson.encodeToString(JsonObject.serializer(), sbomJson(result)))

            format == "table" -> print(renderSbom(result, document))

            else -> {
                println("source: ${sanitizeForTerminal(describe(result.source))}")
                print(sanitizeForTerminal(compactPackageList(document), keepNewlines = true))
                if (result.search != null && document.packages.isEmpty()) System.err.println("no package named like '$packageName'")
            }
        }
    }
}

/**
 * The `--json` output of `kirc artifact sbom` and `kirc analyze packages`: the compact package JSON of the (filtered)
 * packages, with the SBOM's source like the MCP tools give it (`kind`, `description`). `packageCount` counts every
 * package of the image; with a name filter `query` and `matchCount` say how many matched.
 */
internal fun sbomJson(result: SbomResult): JsonObject {
    val compact = compactPackageJson(filteredDocument(result.document, result.search))
    return buildJsonObject {
        put("image", JsonPrimitive(result.image))
        put("platform", JsonPrimitive(result.platform))
        for ((key, value) in compact) put(key, value)
        put("source", CompactJson.encodeToJsonElement(ScanSource.serializer(), result.source))
        put("packageCount", JsonPrimitive(result.document.packages.size))
        result.search?.let { search ->
            put("query", JsonPrimitive(search.query))
            put("matchCount", JsonPrimitive(search.exact.size + search.partial.size))
        }
    }
}

/** `<kind>: <description>` of an SBOM source. */
internal fun describe(source: ScanSource): String =
    "${source.kind} (${source.description})" + source.warning?.let { "\nwarning: $it" }.orEmpty()
