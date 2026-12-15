package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.cli.service.AppendedLayer
import de.cmdjulian.kirc.cli.service.DEFAULT_ARTIFACT_TYPE
import de.cmdjulian.kirc.cli.service.MutateOperation
import de.cmdjulian.kirc.cli.service.MutateRequest
import de.cmdjulian.kirc.cli.service.prepareAppendedLayer
import java.nio.file.Path

/** [layerPreparer] prepares an `--append` layer file, see [prepareAppendedLayer]; tests replace it. */
internal class MutateCommand(private val layerPreparer: (Path) -> AppendedLayer = ::prepareAppendedLayer) :
    CoreSuspendingCliktCommand(name = "mutate") {
    private val auth by AuthOptions()
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val tls by TlsOptions()
    private val platform by PlatformOptions("mutate", default = "current platform; with --attach: the image or index IMAGE points to")
    private val labels: List<String> by option("-l", "--label", help = "Set label KEY=VALUE (repeatable)").multiple()
    private val envs: List<String> by option("-e", "--env", help = "Set env VAR=VALUE (repeatable)").multiple()
    private val annotations: List<String> by option("--annotation", help = "Set manifest annotation KEY=VALUE (repeatable)").multiple()
    private val entrypoint: String? by option("--entrypoint", help = "Set container entrypoint (comma-separated)")
    private val cmd: String? by option("--cmd", help = "Set container cmd (comma-separated)")
    private val appendLayers: List<Path> by option("--append", help = "Append a tar/tar.gz layer file (repeatable)").path(
        mustExist = true,
        canBeDir = false,
    ).multiple()
    private val attachFile: Path? by option("--attach", help = "Attach a file as an OCI 1.1 referrer artifact").path(
        mustExist = true,
        canBeDir = false,
    )
    private val artifactType: String by option(
        "--artifact-type",
        help = "Artifact media type for --attach",
    ).default(DEFAULT_ARTIFACT_TYPE)
    private val tag: String? by option("-t", "--tag", help = "Destination reference (defaults to overwriting IMAGE; not with --attach)")
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be mutated without modifying the registry").flag()
    private val imageRaw: String by argument("IMAGE", help = "Source image reference")

    override fun help(context: Context): String = "Mutate config, labels, env, layers, or attach an OCI artifact."

    override suspend fun run() {
        val isJson = json || globalConfig().json
        val request = MutateRequest(
            image = imageRaw,
            tag = tag,
            platform = platform.selectedPlatform()?.let { platform.platforms.single() },
            labels = labels,
            env = envs,
            annotations = annotations,
            entrypoint = entrypoint?.split(','),
            cmd = cmd?.split(','),
            appendLayers = appendLayers,
            attachFile = attachFile,
            artifactType = artifactType,
            auth = auth.settings(),
            srcAuth = srcAuth.settings(),
            destAuth = destAuth.settings(),
            insecure = tls.insecure,
            dryRun = dryRun,
        )
        val result = usageErrors { MutateOperation(layerPreparer).mutate(request) }
        if (isJson) println(CliJson.encodeToString(MutateOutput.serializer(), result.output)) else println(result.summary)
    }
}
