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
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import java.nio.file.Path

internal class SyncCommand : CoreSuspendingCliktCommand(name = "sync") {
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val srcTls by TlsOptions("src-")
    private val destTls by TlsOptions("dest-")
    private val platform by PlatformOptions()
    private val authfile: Path? by option("--authfile", help = "Path to Docker/containers auth file").path()

    @Suppress("unused") // only docker is supported; the option stays for skopeo's `--src docker`
    private val srcTransport: String by option("--src", help = "Source transport (docker)").choice("docker").default("docker")
    private val destTransportOption: String? by option(
        "--dest",
        help = "Destination transport (docker, oci); default: oci for an oci: destination, docker otherwise",
    ).choice("docker", "oci")
    private val all: Boolean by option("-a", "--all", help = "Copy all architectures").flag()
    private val includeReferrers: Boolean by option(
        "--include-referrers",
        help = "Sync OCI 1.1 referrers (attestations, SBOMs, signatures); --dest docker only",
    ).flag()
    private val tagRegexRaw: String? by option("--tag-regex", help = "Only sync tags matching this regular expression")
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum parallel blob transfers",
    ).int().default(DEFAULT_PARALLELISM)
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be copied without copying").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val sourceRaw: String by argument("SOURCE", help = "Source repository, without a tag or digest (all its tags are synced)")
    private val destinationRaw: String by argument("DESTINATION", help = "Destination repository or directory")

    override fun help(context: Context): String =
        "Mirror all tags of a repository from SOURCE to DESTINATION (unlike 'copy', which transfers one image)."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (selected via --src / --dest):
        |
        || Transport | Side | Target | Example |
        ||---|---|---|---|
        || docker | src, dest | Remote OCI/Docker repository | ghcr.io/org/alpine |
        || oci | dest | Local directory (one OCI layout per tag), also picked by an `oci:` prefix | oci:/tmp/alpine-mirror |
    """.trimMargin()

    /** `--dest`, or the transport the destination's `oci:` / `docker://` prefix names; the two must not disagree. */
    private val destTransport: String by lazy {
        val prefixed = when {
            destinationRaw.startsWith("oci:") -> "oci"
            destinationRaw.startsWith("docker://") -> "docker"
            else -> null
        }
        val requested = destTransportOption
        if (requested != null && prefixed != null && requested != prefixed) {
            throw UsageError("--dest $requested contradicts the destination $destinationRaw")
        }
        requested ?: prefixed ?: "docker"
    }

    override suspend fun run() {
        val _ = destTransport // a --dest that contradicts the destination fails before any request
        if (includeReferrers && destTransport != "docker") {
            throw UsageError("--include-referrers needs --dest docker, OCI layouts hold no referrers")
        }
        val filter = platform.toFilter(all)
        val isJson = json || globalConfig().json
        val effectiveQuiet = quiet || globalConfig().quiet || isJson
        val receipt = ProgressRenderer(effectiveQuiet).use { renderer ->
            syncWithRenderer(filter, renderer, isJson)
        }
        if (isJson) {
            println(CliJson.encodeToString(SyncOutput.serializer(), receipt))
        }
    }

    private suspend fun syncWithRenderer(filter: PlatformFilter?, renderer: ProgressRenderer, isJson: Boolean): SyncOutput {
        val srcRepo = parseRepo(sourceRaw.removePrefix("docker://"))

        createClient(srcAuth, srcTls, listOf(srcRepo.registry), authfile, maxParallel = parallelism).use { srcClient ->
            val tagPattern = tagRegexRaw?.let {
                @Suppress("SwallowedException")
                try {
                    Regex(it)
                } catch (e: IllegalArgumentException) {
                    throw UsageError("invalid --tag-regex: ${e.message}")
                }
            }
            val allTags = srcClient.tags(srcRepo)
            val tags = if (tagPattern != null) allTags.filter { tagPattern.containsMatchIn(it) } else allTags
            if (dryRun) {
                val entries = tags.map { tag ->
                    val srcRef = srcRepo.withTag(Tag(tag)).toString()
                    val destRef = destinationOf(tag)
                    if (!isJson) {
                        println("DRY-RUN: would sync $srcRef -> $destRef")
                    }
                    SyncTagEntry(tag = tag, source = srcRef, destination = destRef)
                }
                return SyncOutput(source = sourceRaw, destination = destinationRaw, dryRun = true, tags = entries)
            }
            val synced = ArrayList<SyncTagEntry>(tags.size)
            when (destTransport) {
                "docker" -> {
                    val destRepo = destinationRepository()
                    createClient(destAuth, destTls, listOf(destRepo.registry), authfile, maxParallel = parallelism).use { destClient ->
                        for (tagName in tags) {
                            val t = Tag(tagName)
                            val srcRef = srcRepo.withTag(t)
                            val destRef = destRepo.withTag(t)
                            val result = srcClient.images().copy(
                                srcRef,
                                destRef,
                                platforms = filter,
                                parallelism = parallelism,
                                referrers = includeReferrers,
                                destinationClient = destClient,
                                progress = renderer::onEvent,
                            )
                            renderer.finish("synced $tagName", result)
                            synced += SyncTagEntry(
                                tag = tagName,
                                source = srcRef.toString(),
                                destination = destRef.toString(),
                                manifests = result.manifests.size,
                                blobs = result.blobs.size,
                                transferredBytes = result.transferredBytes,
                            )
                        }
                    }
                }

                "oci" -> {
                    for (tagName in tags) {
                        val t = Tag(tagName)
                        val srcRef = srcRepo.withTag(t)
                        val targetDir = ociDestination(tagName)
                        val result = srcClient.images().pull(
                            srcRef,
                            targetDir,
                            platforms = filter,
                            parallelism = parallelism,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("synced $tagName", result)
                        synced += SyncTagEntry(
                            tag = tagName,
                            source = srcRef.toString(),
                            destination = targetDir.toString(),
                            manifests = result.manifests.size,
                            blobs = result.blobs.size,
                            transferredBytes = result.transferredBytes,
                        )
                    }
                }

                else -> throw UsageError("unsupported --dest transport: $destTransport")
            }
            return SyncOutput(source = sourceRaw, destination = destinationRaw, dryRun = false, tags = synced)
        }
    }

    /** Where tag [tag] is synced to, as the real sync reports it, so a dry run names the same destinations. */
    private fun destinationOf(tag: String): String = when (destTransport) {
        "docker" -> destinationRepository().withTag(Tag(tag)).toString()
        "oci" -> ociDestination(tag).toString()
        else -> throw UsageError("unsupported --dest transport: $destTransport")
    }

    private fun destinationRepository(): RepositoryRef = parseRepo(destinationRaw.removePrefix("docker://"))

    /** One OCI layout per tag below the destination directory. */
    private fun ociDestination(tag: String): Path = Path.of(destinationRaw.removePrefix("oci:")).resolve(tag)
}
