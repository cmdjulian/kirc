package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.ProvenanceMaterial
import de.cmdjulian.kirc.cli.service.ProvenanceRequest
import de.cmdjulian.kirc.cli.service.ProvenanceSummary
import de.cmdjulian.kirc.cli.service.imageProvenance
import de.cmdjulian.kirc.cli.supplychain.osv.CompactJson
import kotlinx.serialization.json.JsonElement

/** `kirc provenance`: how an image was built, from its SLSA provenance. */
internal class ProvenanceCommand : CoreSuspendingCliktCommand(name = "provenance") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("provenance")
    private val noCheckBase: Boolean by option(
        "--no-check-base",
        help = "Do not check whether the base images' tags still point to the digests the image was built from",
    ).flag()
    private val jsonOutput: Boolean by option("--json", help = "Output the provenance summary as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to show the provenance of")

    override fun help(context: Context): String =
        "Show how an image was built from its SLSA provenance (BuildKit attestation, OCI referrer or verified cosign " +
            "attestation): builder, source repository and commit, Dockerfile, build args, base images and build times. " +
            "Base images are checked for newer digests behind their tags."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val _ = platform.selectedPlatform()
        val request = ProvenanceRequest(image, platform.platforms.singleOrNull(), registryAccess(auth, tls), checkBase = !noCheckBase)
        val summary = usageErrors { imageProvenance(request) }
        if (jsonOutput || globalConfig().json) {
            // compact: the fields a provenance does not record are left out, not printed as null
            val json = CompactJson.encodeToJsonElement(ProvenanceSummary.serializer(), summary)
            println(CliJson.encodeToString(JsonElement.serializer(), json))
            return
        }
        provenanceLines(summary).forEach { println(sanitizeForTerminal(it)) }
    }
}

/** The plain-text view of [summary]: one `key: value` line per known field, then the build args and materials. */
internal fun provenanceLines(summary: ProvenanceSummary): List<String> = buildList {
    fun field(name: String, value: Any?) {
        if (value != null) add("${"$name:".padEnd(FIELD_WIDTH)} $value")
    }
    field("image", "${summary.image} (${summary.platform})")
    field("provenance", "${summary.predicateType} from ${summary.source}")
    field("builder", summary.builderId)
    field("build type", summary.buildType)
    field("repository", summary.sourceRepository)
    field("ref", summary.sourceRef)
    field("commit", summary.sourceCommit)
    field("entry point", summary.entryPoint)
    field("frontend", summary.frontend)
    field("target", summary.target)
    field("started", summary.startedOn)
    field("finished", summary.finishedOn)
    field("reproducible", summary.reproducible)
    field("invocation", summary.invocationId)
    if (summary.buildArgs.isNotEmpty()) {
        add("build args:")
        summary.buildArgs.forEach { (key, value) -> add("  $key=$value") }
    }
    if (summary.materials.isNotEmpty()) {
        add("materials:")
        summary.materials.forEach { add("  " + materialLine(it)) }
    }
    summary.notes.forEach { add("note: $it") }
}

private fun materialLine(material: ProvenanceMaterial): String = buildString {
    append(material.image ?: material.uri)
    material.digest?.let { append(" ").append(it) }
    material.baseImage?.let { check ->
        append("  [").append(check.status)
        check.currentDigest?.let { append(": tag now at ").append(it) }
        if (check.currentDigest == null) check.message?.let { append(": ").append(it) }
        append("]")
    }
}

private const val FIELD_WIDTH = 13
