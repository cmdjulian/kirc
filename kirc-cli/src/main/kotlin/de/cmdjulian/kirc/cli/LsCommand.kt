package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class LsCommand : CoreSuspendingCliktCommand(name = "ls") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val json: Boolean by option("--json", help = "Output JSON (Skopeo list-tags format)").flag()
    private val plain: Boolean by option("-1", "--plain", help = "Output one entry per line (no metadata fetches)").flag()
    private val wide: Boolean by option("-w", "--wide", help = "Include labels, annotations, and env vars in table output").flag()
    private val limit: Int by option("--limit", help = "Maximum tags to fetch metadata for in table mode").int().default(DEFAULT_LS_LIMIT)
    private val all: Boolean by option("--all", help = "Fetch metadata for all tags (overrides --limit)").flag()
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum concurrent tag metadata fetches",
    ).int().default(DEFAULT_PARALLELISM)
    private val targetRaw: String by argument(
        "TARGET",
        help = "Registry host (catalog, e.g. ghcr.io) or repository (tags, e.g. ghcr.io/org/app)",
    )

    override fun help(context: Context): String = "List repositories of a registry or tags of a repository."

    override fun helpEpilog(context: Context): String = """
        |**Examples:**
        |
        || Target | Command | Description |
        ||---|---|---|
        || Registry | `kirc ls ghcr.io` | List repositories in registry (with tag counts) |
        || Repository | `kirc ls ghcr.io/org/app` | List newest tags with platforms, size, and layers |
        || Wide | `kirc ls ghcr.io/org/app --wide` | Include labels, annotations, and env vars |
    """.trimMargin()

    override suspend fun run() {
        val effectiveJson = json || globalConfig().json
        if (effectiveJson && plain) throw UsageError("--json and --plain exclude each other")
        if (limit < 0) throw UsageError("--limit must not be negative")
        if (parallelism < 1) throw UsageError("--parallelism must be at least 1")
        val clean = targetRaw.removePrefix("docker://").trimEnd('/')
        val target = if ('/' in clean) parseRepo(clean).registry else Registry(clean)
        createClient(auth, tls, listOf(target)).use { client ->
            if ('/' !in clean) {
                val registry = Registry(clean)
                val repos = client.catalog(registry)
                when {
                    effectiveJson -> println(CliJson.encodeToString(CatalogOutput.serializer(), CatalogOutput(registry.value, repos)))

                    plain -> repos.forEach { println(sanitizeForTerminal(it)) }

                    else -> {
                        val selectedRepos = if (all) repos else repos.take(limit)
                        val semaphore = Semaphore(parallelism)
                        val rows = coroutineScope {
                            selectedRepos.mapIndexed { idx, repoName ->
                                async {
                                    semaphore.withPermit {
                                        val repoRef = RepositoryRef(registry, Repository(repoName))
                                        val tags = runCatching {
                                            sortTagsNewestFirst(client.tags(repoRef))
                                        }.getOrNull()
                                        val newest = if (wide && !tags.isNullOrEmpty()) {
                                            fetchTagRow(client, repoRef, tags.first())
                                        } else {
                                            null
                                        }
                                        CatalogRow(
                                            index = idx + 1,
                                            repository = repoName,
                                            tagCount = tags?.size,
                                            sampleTags = tags.orEmpty().take(if (wide) 6 else 3),
                                            latestDigest = newest?.digest.orEmpty(),
                                            latestPlatforms = newest?.platforms.orEmpty(),
                                            latestSizeBytes = newest?.sizeBytes,
                                            latestCreated = newest?.created.orEmpty(),
                                        )
                                    }
                                }
                            }.awaitAll()
                        }
                        CliTables.renderCatalogTable(registry.value, rows, wide, repos.size)
                    }
                }
            } else {
                val repo = parseRepo(clean)
                val tags = sortTagsNewestFirst(client.tags(repo))
                when {
                    effectiveJson -> println(CliJson.encodeToString(ListTagsOutput.serializer(), ListTagsOutput(repo.toString(), tags)))

                    plain -> tags.forEach { println(sanitizeForTerminal(it)) }

                    else -> {
                        val selectedTags = if (all) tags else tags.take(limit)
                        val semaphore = Semaphore(parallelism)
                        val rows = coroutineScope {
                            selectedTags.map { tagName ->
                                async {
                                    semaphore.withPermit {
                                        fetchTagRow(client, repo, tagName)
                                    }
                                }
                            }.awaitAll()
                        }
                        CliTables.renderTagsTable(repo.toString(), rows, wide, tags.size)
                    }
                }
            }
        }
    }

    private suspend fun fetchTagRow(client: SuspendingRegistryClient, repo: RepositoryRef, tagName: String): TagRow = runCatching {
        val ref = repo.withTag(Tag(tagName))
        val topLevel = client.manifest(ref)
        val index = topLevel.parsed as? ImageIndex
        val resolved = client.images().resolve(ref)
        val manifest = resolved.manifest.parsed as ImageManifest
        val config = resolved.config.parsed
        val configPlatform = platformText(config.os, config.architecture, config.variant)
        val platforms = if (index != null) {
            index.manifests.mapNotNull { it.platform }.filter { it.os != "unknown" && it.architecture != "unknown" }
                .joinToString(", ") { platformText(it.os, it.architecture, it.variant) }
                .ifEmpty { configPlatform }
        } else {
            configPlatform
        }
        val sizeBytes = manifest.config.size + manifest.layers.sumOf { it.size }
        TagRow(
            tag = tagName,
            digest = topLevel.digest.toString(),
            platforms = platforms,
            sizeBytes = sizeBytes,
            layerCount = manifest.layers.size,
            created = config.created.orEmpty(),
            labels = config.config?.labels.orEmpty(),
            annotations = (index?.annotations.orEmpty()) + manifest.annotations,
            env = config.config?.env.orEmpty(),
        )
    }.getOrElse {
        TagRow(tagName, "(error)", "-", null, null, "", emptyMap(), emptyMap(), emptyList())
    }

    private companion object {
        const val DEFAULT_LS_LIMIT = 20
    }
}
