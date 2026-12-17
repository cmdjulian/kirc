package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.optionalValue
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.cli.service.AppendedLayer
import de.cmdjulian.kirc.cli.service.MutateOperation
import de.cmdjulian.kirc.cli.service.MutateRequest
import de.cmdjulian.kirc.cli.service.STRIP_ALL
import de.cmdjulian.kirc.cli.service.prepareAppendedLayer
import java.nio.file.Path

/** [layerPreparer] prepares an `--append` layer file, see [prepareAppendedLayer]; tests replace it. */
internal class MutateCommand(private val layerPreparer: (Path) -> AppendedLayer = ::prepareAppendedLayer) :
    CoreSuspendingCliktCommand(name = "mutate") {
    private val auth by AuthOptions()
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("mutate")
    private val labels: List<String> by option("-l", "--label", help = "Set label KEY=VALUE (repeatable)").multiple()
    private val envs: List<String> by option("-e", "--env", help = "Set env VAR=VALUE (repeatable)").multiple()
    private val annotations: List<String> by option("--annotation", help = "Set manifest annotation KEY=VALUE (repeatable)").multiple()
    private val entrypoint: String? by option("--entrypoint", help = "Set container entrypoint (comma-separated)")
    private val cmd: String? by option("--cmd", help = "Set container cmd (comma-separated)")
    private val appendLayers: List<Path> by option("--append", help = "Append a tar/tar.gz layer file (repeatable)").path(
        mustExist = true,
        canBeDir = false,
    ).multiple()
    private val stripInlineCache: Boolean by option(
        "--strip-inline-cache",
        help = "Remove the BuildKit inline cache (--cache-to type=inline) from the config",
    ).flag()
    private val removeLabels: List<String> by option("--remove-label", help = "Remove label KEY (repeatable)").multiple()
    private val removeEnv: List<String> by option("--remove-env", help = "Remove env VAR (repeatable)").multiple()
    private val removeAnnotations: List<String> by option("--remove-annotation", help = "Remove manifest annotation KEY (repeatable)")
        .multiple()
    private val stripAttestations: String? by option(
        "--strip-attestations",
        metavar = "TYPE",
        help = "Remove the BuildKit attestations of an index: all (default), or only =sbom or =provenance",
    ).optionalValue(STRIP_ALL, acceptsUnattachedValue = false)
    private val removePlatforms: List<String> by option(
        "--remove-platform",
        metavar = "PLATFORM",
        help = "Remove an os/arch[/variant] image and its attestations from an index (repeatable)",
    ).multiple()
    private val tag: String? by option("-t", "--tag", help = "Destination reference (defaults to overwriting IMAGE)")
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be mutated without modifying the registry").flag()
    private val imageRaw: String by argument("IMAGE", help = "Source image reference")

    override fun help(context: Context): String = "Change an image: config, labels, layers, attestations or platforms."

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
            stripInlineCache = stripInlineCache,
            removeLabels = removeLabels,
            removeEnv = removeEnv,
            removeAnnotations = removeAnnotations,
            stripAttestations = stripAttestations,
            removePlatforms = removePlatforms,
            auth = auth.settings(),
            srcAuth = srcAuth.settings(),
            destAuth = destAuth.settings(),
            insecure = tls.insecure,
            dryRun = dryRun,
            cache = cache.cache(),
        )
        val result = progressView(silent = isJson).track { usageErrors { MutateOperation(layerPreparer).mutate(request, it) } }
        when {
            isJson -> println(CliJson.encodeToString(MutateOutput.serializer(), result.output))
            !globalConfig().quiet || request.dryRun -> println(result.summary)
        }
    }
}
