package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.ArtifactCacheOutput
import de.cmdjulian.kirc.cli.service.ArtifactCacheRequest
import de.cmdjulian.kirc.cli.service.ArtifactCatRequest
import de.cmdjulian.kirc.cli.service.ArtifactListOutput
import de.cmdjulian.kirc.cli.service.ArtifactListRequest
import de.cmdjulian.kirc.cli.service.ArtifactPullOutput
import de.cmdjulian.kirc.cli.service.ArtifactPullRequest
import de.cmdjulian.kirc.cli.service.ArtifactPushOutput
import de.cmdjulian.kirc.cli.service.ArtifactPushRequest
import de.cmdjulian.kirc.cli.service.ArtifactRmOutput
import de.cmdjulian.kirc.cli.service.ArtifactRmRequest
import de.cmdjulian.kirc.cli.service.ArtifactShowOutput
import de.cmdjulian.kirc.cli.service.ArtifactShowRequest
import de.cmdjulian.kirc.cli.service.DEFAULT_ARTIFACT_TYPE
import de.cmdjulian.kirc.cli.service.catArtifact
import de.cmdjulian.kirc.cli.service.listArtifacts
import de.cmdjulian.kirc.cli.service.pullArtifact
import de.cmdjulian.kirc.cli.service.pushArtifact
import de.cmdjulian.kirc.cli.service.readCache
import de.cmdjulian.kirc.cli.service.removeArtifact
import de.cmdjulian.kirc.cli.service.showArtifact

/**
 * `kirc artifact`: everything that is not an image. Generic commands work on any artifact (`list` what is attached to
 * an image, `show` one, `cat` a file of it, `pull`, `push` and `rm` one); `sbom`, `provenance` and `cache`
 * interpret attestations and BuildKit caches.
 */
internal class ArtifactCommand : CoreSuspendingCliktCommand(name = "artifact") {
    init {
        registerQuietOption()
    }

    init {
        subcommands(
            ArtifactListCommand(),
            ArtifactShowCommand(),
            ArtifactCatCommand(),
            ArtifactPullCommand(),
            ArtifactPushCommand(),
            ArtifactRmCommand(),
            SbomCommand(),
            ProvenanceCommand(),
            ArtifactCacheCommand(),
        )
    }

    override fun help(context: Context): String =
        "Discover, read, push and remove OCI artifacts: attestations, signatures, caches and files."

    override fun helpEpilog(context: Context): String = ARTIFACT_EXAMPLES

    override suspend fun run() = Unit
}

/** `kirc artifact list IMAGE`: the attestations, referrers, cosign tags and inline cache of an image. */
private class ArtifactListCommand : CoreSuspendingCliktCommand(name = "list") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("artifact list")
    private val jsonOutput: Boolean by option("--json", help = "Output the artifacts as JSON").flag()
    private val image: String by argument("IMAGE", help = "Image to list the artifacts of")

    override fun help(context: Context): String = "List what is attached to an image."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        val config = loadConfig()
        val json = jsonOutput || globalConfig().json
        val request = ArtifactListRequest(image, platform.resolvedPlatform(config), registryAccess(auth, tls, cache, config))
        val output = progressView(silent = json).track { usageErrors { listArtifacts(request, it) } }
        if (json) {
            println(CliJson.encodeToString(ArtifactListOutput.serializer(), output))
        } else {
            print(renderArtifactList(output))
        }
    }
}

/** `kirc artifact show REFERENCE`: an artifact's kind, files, config and annotations, without reading its files. */
private class ArtifactShowCommand : CoreSuspendingCliktCommand(name = "show") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val jsonOutput: Boolean by option("--json", help = "Output the artifact as JSON").flag()
    private val reference: String by argument("REFERENCE", help = "The artifact: a tag or repo@digest (see artifact list)")

    override fun help(context: Context): String = "Show what an artifact is and which files it holds."

    override suspend fun run() {
        val config = loadConfig()
        val json = jsonOutput || globalConfig().json
        val request = ArtifactShowRequest(reference, registryAccess(auth, tls, cache, config))
        val output = progressView(silent = json).track { usageErrors { showArtifact(request, it) } }
        if (json) {
            println(CliJson.encodeToString(ArtifactShowOutput.serializer(), output))
        } else {
            print(renderArtifactShow(output))
        }
    }
}

/** `kirc artifact cat REFERENCE [FILE]`: one file of an artifact, byte for byte to stdout. */
private class ArtifactCatCommand : CoreSuspendingCliktCommand(name = "cat") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val reference: String by argument("REFERENCE", help = "The artifact: a tag or repo@digest (see artifact list)")
    private val file: String? by argument(
        "FILE",
        help = "The file: its title, a digest prefix or its position (from 1); optional when there is only one",
    ).optional()

    override fun help(context: Context): String = "Print one file of an artifact."

    override suspend fun run() {
        val config = loadConfig()
        val request = ArtifactCatRequest(reference, file, registryAccess(auth, tls, cache, config))
        val _ = progressView().track { usageErrors { catArtifact(request, System.out, it) } }
    }
}

/** `kirc artifact pull REFERENCE [DEST]`: the files of an artifact into a directory, or a tar to stdout. */
private class ArtifactPullCommand : CoreSuspendingCliktCommand(name = "pull") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val overwrite: Boolean by option("--overwrite", help = "Replace files that exist").flag()
    private val jsonOutput: Boolean by option("--json", help = "Output the pulled files as JSON").flag()
    private val reference: String by argument("REFERENCE", help = "The artifact: a tag or repo@digest (see artifact list)")
    private val destination: String? by argument("DEST", help = "Directory to write the files to (default: .); - writes a tar to stdout")
        .optional()

    override fun help(context: Context): String = "Download the files of an artifact."

    override suspend fun run() {
        val config = loadConfig()
        val request = ArtifactPullRequest(reference, destination, overwrite, registryAccess(auth, tls, cache, config))
        val json = jsonOutput || globalConfig().json
        val output =
            progressView(silent = json, report = destination != "-").track { usageErrors { pullArtifact(request, System.out, it) } }
        when {
            output.destination == "-" -> Unit
            json -> println(CliJson.encodeToString(ArtifactPullOutput.serializer(), output))
            else -> output.files.forEach { println("${sanitizeForTerminal(it.path.orEmpty())}  ${ProgressRenderer.formatBytes(it.size)}") }
        }
    }
}

/** `kirc artifact push REFERENCE FILE...`: local files as one OCI artifact, optionally attached to an image. */
private class ArtifactPushCommand : CoreSuspendingCliktCommand(name = "push") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("artifact push", default = "the subject as it is (an index as a whole)")
    private val subject: String? by option("--subject", help = "Attach to this image (tag or digest in the same repository)")
    private val artifactType: String? by option(
        "--artifact-type",
        help = "Artifact type (default with an empty config: $DEFAULT_ARTIFACT_TYPE)",
    )
    private val config: String? by option("--config", help = "JSON config file, PATH[:MEDIA_TYPE] (default: the empty config)")
    private val annotations: List<String> by option("--annotation", help = "Manifest annotation KEY=VALUE (repeatable)").multiple()
    private val jsonOutput: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be pushed without pushing").flag()
    private val reference: String by argument("REFERENCE", help = "Destination repo:tag; with --subject the bare repo pushes by digest")
    private val files: List<String> by argument("FILE", help = "Files to push, PATH[:MEDIA_TYPE] each (default application/octet-stream)")
        .multiple(required = true)

    override fun help(context: Context): String = "Push files as an OCI artifact, or attach them to an image."

    override suspend fun run() {
        val userConfig = loadConfig()
        val request = ArtifactPushRequest(
            reference = reference,
            files = files,
            artifactType = artifactType,
            config = config,
            subject = subject,
            platform = platform.selectedPlatform()?.let { platform.platforms.single() },
            annotations = annotations,
            access = registryAccess(auth, tls, userConfig),
            dryRun = dryRun,
        )
        val json = jsonOutput || globalConfig().json
        val output = progressView(silent = json).track { usageErrors { pushArtifact(request, it) } }
        when {
            json -> println(CliJson.encodeToString(ArtifactPushOutput.serializer(), output))
            output.dryRun -> println("DRY-RUN: would push ${output.files.joinToString { it.title.orEmpty() }} to ${output.reference}")
            else -> println("${output.reference}@${output.digest}" + output.subject?.let { " -> $it" }.orEmpty())
        }
    }
}

/** `kirc artifact rm REFERENCE`: deletes an artifact and removes it from its subject's referrers tag. */
private class ArtifactRmCommand : CoreSuspendingCliktCommand(name = "rm") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val jsonOutput: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be deleted without deleting").flag()
    private val reference: String by argument("REFERENCE", help = "The artifact: a tag or repo@digest (see artifact list)")

    override fun help(context: Context): String = "Delete an artifact, e.g. an attached SBOM or signature."

    override suspend fun run() {
        val config = loadConfig()
        val json = jsonOutput || globalConfig().json
        val request = ArtifactRmRequest(reference, registryAccess(auth, tls, config), dryRun)
        val output = progressView(silent = json).track { usageErrors { removeArtifact(request, it) } }
        when {
            json -> println(CliJson.encodeToString(ArtifactRmOutput.serializer(), output))
            output.dryRun -> println("DRY-RUN: would delete ${output.kind} ${output.digest}")
            else -> println("deleted ${output.kind} ${output.digest}")
        }
    }
}

/** `kirc artifact cache REFERENCE`: a BuildKit registry cache, or the inline cache in an image's config. */
private class ArtifactCacheCommand : CoreSuspendingCliktCommand(name = "cache") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("artifact cache")
    private val jsonOutput: Boolean by option("--json", help = "Output the cache as JSON").flag()
    private val reference: String by argument(
        "REFERENCE",
        help = "A registry cache (--cache-to type=registry) or an image with an inline cache",
    )

    override fun help(context: Context): String = "Show a BuildKit cache: records, layers and size."

    override fun helpEpilog(context: Context): String = CONTENT_LOCATIONS_EPILOG

    override suspend fun run() {
        val config = loadConfig()
        val request = ArtifactCacheRequest(reference, platform.resolvedPlatform(config), registryAccess(auth, tls, cache, config))
        val json = jsonOutput || globalConfig().json
        val output = progressView(silent = json).track { usageErrors { readCache(request, it) } }
        if (json) {
            println(CliJson.encodeToString(ArtifactCacheOutput.serializer(), output))
        } else {
            print(renderArtifactCache(output))
        }
    }
}

/** The examples of `kirc artifact --help`. */
internal val ARTIFACT_EXAMPLES: String = """
    ```
    Examples:
      kirc artifact list nginx:1.27                       What is attached to an image
      kirc artifact show ghcr.io/org/chart:1.0            An artifact's kind, files and config
      kirc artifact cat ghcr.io/org/app@sha256:… FILE     One file of it to stdout
      kirc artifact pull ghcr.io/org/chart:1.0 out/       Its files into a directory (- = tar)
      kirc artifact push --subject ghcr.io/org/app:1.0 \
        ghcr.io/org/app sbom.json:application/spdx+json   Attach a file to an image
      kirc artifact rm ghcr.io/org/app@sha256:…           Delete an attached artifact
      kirc artifact sbom nginx:1.27                       The attached SBOM
      kirc artifact provenance nginx:1.27                 How the image was built
      kirc artifact cache ghcr.io/org/app:buildcache      A BuildKit cache (registry or inline)
    ```
""".trimIndent()
