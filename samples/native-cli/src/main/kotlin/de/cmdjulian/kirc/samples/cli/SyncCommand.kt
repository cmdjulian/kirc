package de.cmdjulian.kirc.samples.cli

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
import de.cmdjulian.kirc.model.Tag
import java.nio.file.Path

internal class SyncCommand : CoreSuspendingCliktCommand(name = "sync") {
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val srcTls by TlsOptions("src-")
    private val destTls by TlsOptions("dest-")
    private val platform by PlatformOptions()
    private val authfile: Path? by option("--authfile", help = "Path to Docker/containers auth file").path()
    private val srcTransport: String by option("--src", help = "Source transport (docker, oci)").choice("docker", "oci").default("docker")
    private val destTransport: String by option("--dest", help = "Destination transport (docker, oci)").choice("docker", "oci").default(
        "docker",
    )
    private val all: Boolean by option("-a", "--all", help = "Copy all architectures").flag()
    private val includeReferrers: Boolean by option(
        "--include-referrers",
        help = "Sync OCI 1.1 referrers (attestations, SBOMs, signatures)",
    ).flag()
    private val tagRegexRaw: String? by option("--tag-regex", help = "Only sync tags matching this regular expression")
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum parallel blob transfers",
    ).int().default(DEFAULT_PARALLELISM)
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be copied without copying").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val sourceRaw: String by argument("SOURCE", help = "Source repository or reference")
    private val destinationRaw: String by argument("DESTINATION", help = "Destination repository or directory")

    override fun help(context: Context): String =
        "Mirror all tags of a repository from SOURCE to DESTINATION (unlike 'copy', which transfers one image)."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (selected via --src / --dest):
        |
        || Transport | Side | Target | Example |
        ||---|---|---|---|
        || docker | src, dest | Remote OCI/Docker repository | ghcr.io/org/alpine |
        || oci | dest | Local directory (one OCI layout per tag) | /tmp/alpine-mirror |
    """.trimMargin()

    override suspend fun run() {
        if (srcTransport != "docker") throw UsageError("sync currently supports --src docker")
        val filter = platform.toFilter(all)
        ProgressRenderer(quiet).use { renderer ->
            syncWithRenderer(filter, renderer)
        }
    }

    private suspend fun syncWithRenderer(filter: PlatformFilter?, renderer: ProgressRenderer) {
        val srcRepo = parseRepo(sourceRaw.removePrefix("docker://"))

        createClient(srcAuth, srcTls.verifyTls, authfile).use { srcClient ->
            val tagPattern = tagRegexRaw?.let {
                try {
                    Regex(it)
                } catch (e: IllegalArgumentException) {
                    throw UsageError("invalid --tag-regex: ${e.message}")
                }
            }
            val allTags = srcClient.tags(srcRepo)
            val tags = if (tagPattern != null) allTags.filter { tagPattern.containsMatchIn(it) } else allTags
            if (dryRun) {
                for (tag in tags) {
                    println("DRY-RUN: would sync ${srcRepo.withTag(Tag(tag))} -> $destinationRaw:$tag")
                }
                return
            }
            when (destTransport) {
                "docker" -> {
                    val destRepo = parseRepo(destinationRaw.removePrefix("docker://"))
                    createClient(destAuth, destTls.verifyTls, authfile).use { destClient ->
                        for (tagName in tags) {
                            val t = Tag(tagName)
                            val result = srcClient.images().copy(
                                srcRepo.withTag(t),
                                destRepo.withTag(t),
                                platforms = filter,
                                parallelism = parallelism,
                                referrers = includeReferrers,
                                destinationClient = destClient,
                                progress = renderer::onEvent,
                            )
                            renderer.finish("synced $tagName", result)
                        }
                    }
                }

                "oci" -> {
                    val baseDir = Path.of(destinationRaw)
                    for (tagName in tags) {
                        val t = Tag(tagName)
                        val result = srcClient.images().pull(
                            srcRepo.withTag(t),
                            baseDir.resolve(tagName),
                            platforms = filter,
                            parallelism = parallelism,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("synced $tagName", result)
                    }
                }

                else -> throw UsageError("unsupported --dest transport: $destTransport")
            }
        }
    }
}
