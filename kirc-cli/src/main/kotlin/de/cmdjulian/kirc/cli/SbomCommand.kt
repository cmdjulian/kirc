package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import de.cmdjulian.kirc.cli.service.SbomRequest
import de.cmdjulian.kirc.cli.service.SbomResult
import de.cmdjulian.kirc.cli.service.filteredDocument
import de.cmdjulian.kirc.cli.service.imageSbom
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.sbom.compactPackageJson
import de.cmdjulian.kirc.cli.supplychain.sbom.compactPackageList
import de.cmdjulian.kirc.cli.supplychain.sbom.toCycloneDx
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** `kirc sbom`: the packages of an image, from an attached SBOM or generated from its layers. */
internal class SbomCommand : CoreSuspendingCliktCommand(name = "sbom") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("sbom")
    private val generate: Boolean by option(
        "--generate",
        help = "Generate the SBOM from the layers even if the image has one attached",
    ).flag()
    private val packageName: String? by option(
        "--package",
        help = "Only the packages named like this (exact names first, then names containing it), e.g. openssl",
    )
    private val jsonOutput: Boolean by option("--json", help = "Output the packages as compact JSON").flag()
    private val plain: Boolean by option("--plain", help = "Output one line per package (type, name, version, location)").flag()
    private val format: String? by option("--format", help = "Output a full SBOM document instead of the package list").choice("cyclonedx")
    private val image: String by argument("IMAGE", help = "Image to list the packages of")

    override fun help(context: Context): String =
        "List the packages of an image (OS packages, Java, npm, Python, Go). Uses the SBOM attached to the image (a BuildKit " +
            "attestation, an OCI referrer or a verified cosign attestation) or generates one from the layers."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val json = jsonOutput || globalConfig().json
        if (listOf(json, plain, format != null).count { it } > 1) throw UsageError("--json, --plain and --format exclude each other")
        val _ = platform.selectedPlatform()
        val request = SbomRequest(image, platform.platforms.singleOrNull(), registryAccess(auth, tls), generate, packageName)
        val spinner = StepSpinner(enabled = !json && format == null && !globalConfig().quiet && isStderrTerminal())
        val result = spinner.track { usageErrors { imageSbom(request, it) } }
        val document = filteredDocument(result.document, result.search)
        when {
            format != null -> println(CliJson.encodeToString(JsonObject.serializer(), toCycloneDx(document, CliVersion.VERSION)))

            json -> println(CliJson.encodeToString(JsonObject.serializer(), sbomJson(result)))

            !plain -> print(renderSbom(result, document))

            else -> {
                println("source: ${sanitizeForTerminal(describe(result.source))}")
                print(sanitizeForTerminal(compactPackageList(document), keepNewlines = true))
                if (result.search != null && document.packages.isEmpty()) System.err.println("no package named like '$packageName'")
            }
        }
    }
}

/** The `--json` output of `kirc sbom`: the compact package JSON with the SBOM's source. */
internal fun sbomJson(result: SbomResult): JsonObject {
    val compact = compactPackageJson(filteredDocument(result.document, result.search))
    return buildJsonObject {
        put("image", JsonPrimitive(result.image))
        put("platform", JsonPrimitive(result.platform))
        put("sbomSource", JsonPrimitive(result.source.kind))
        for ((key, value) in compact) put(key, value)
        put("source", JsonPrimitive(result.source.description))
    }
}

/** `<kind>: <description>` of an SBOM source. */
internal fun describe(source: ScanSource): String = "${source.kind} (${source.description})"
