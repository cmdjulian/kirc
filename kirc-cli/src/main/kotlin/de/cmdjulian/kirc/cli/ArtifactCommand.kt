package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.ArtifactCatRequest
import de.cmdjulian.kirc.cli.service.ArtifactListOutput
import de.cmdjulian.kirc.cli.service.ArtifactListRequest
import de.cmdjulian.kirc.cli.service.ArtifactShowOutput
import de.cmdjulian.kirc.cli.service.ArtifactShowRequest
import de.cmdjulian.kirc.cli.service.catArtifact
import de.cmdjulian.kirc.cli.service.listArtifacts
import de.cmdjulian.kirc.cli.service.showArtifact

/**
 * `kirc artifact`: everything that is not an image. Generic commands work on any artifact (`list` what is attached to
 * an image, `show` one, `cat` a file of it); `sbom` and `provenance` interpret attestations.
 */
internal class ArtifactCommand : CoreSuspendingCliktCommand(name = "artifact") {
    init {
        subcommands(ArtifactListCommand(), ArtifactShowCommand(), ArtifactCatCommand(), SbomCommand(), ProvenanceCommand())
    }

    override fun help(context: Context): String = "Discover and read OCI artifacts: attestations, signatures, caches and files."

    override fun helpEpilog(context: Context): String = """
        ```
        Examples:
          kirc artifact list nginx:1.27                       What is attached to an image
          kirc artifact show ghcr.io/org/chart:1.0            An artifact's kind, files and config
          kirc artifact cat ghcr.io/org/app@sha256:… FILE     One file of it to stdout
          kirc artifact sbom nginx:1.27                       The attached SBOM
          kirc artifact provenance nginx:1.27                 How the image was built
        ```
    """.trimIndent()

    override suspend fun run() = Unit
}

/** `kirc artifact list IMAGE`: the attestations, referrers, cosign tags and inline cache of an image. */
private class ArtifactListCommand : CoreSuspendingCliktCommand(name = "list") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("artifact list")
    private val jsonOutput: Boolean by option("--json", help = "Output the artifacts as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to list the artifacts of")

    override fun help(context: Context): String = "List what is attached to an image."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG.trimMargin()

    override suspend fun run() {
        val _ = platform.selectedPlatform()
        val output = usageErrors {
            listArtifacts(ArtifactListRequest(image, platform.platforms.singleOrNull(), registryAccess(auth, tls)))
        }
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(ArtifactListOutput.serializer(), output))
        } else {
            print(renderArtifactList(output))
        }
    }
}

/** `kirc artifact show REFERENCE`: an artifact's kind, files, config and annotations, without reading its files. */
private class ArtifactShowCommand : CoreSuspendingCliktCommand(name = "show") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val jsonOutput: Boolean by option("--json", help = "Output the artifact as JSON").flag()
    private val reference: String by argument("REFERENCE", help = "The artifact: a tag or repo@digest (see artifact list)")

    override fun help(context: Context): String = "Show what an artifact is and which files it holds."

    override suspend fun run() {
        val output = usageErrors { showArtifact(ArtifactShowRequest(reference, registryAccess(auth, tls))) }
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(ArtifactShowOutput.serializer(), output))
        } else {
            print(renderArtifactShow(output))
        }
    }
}

/** `kirc artifact cat REFERENCE [FILE]`: one file of an artifact, byte for byte to stdout. */
private class ArtifactCatCommand : CoreSuspendingCliktCommand(name = "cat") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val reference: String by argument("REFERENCE", help = "The artifact: a tag or repo@digest (see artifact list)")
    private val file: String? by argument(
        "FILE",
        help = "The file: its title, a digest prefix or its position (from 1); optional when there is only one",
    ).optional()

    override fun help(context: Context): String = "Print one file of an artifact."

    override suspend fun run() {
        val _ = usageErrors { catArtifact(ArtifactCatRequest(reference, file, registryAccess(auth, tls)), System.out) }
    }
}
