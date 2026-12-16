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
import de.cmdjulian.kirc.cli.service.DEFAULT_LS_LIMIT
import de.cmdjulian.kirc.cli.service.LsRequest
import de.cmdjulian.kirc.cli.service.LsResult
import de.cmdjulian.kirc.cli.service.listTarget

internal class LsCommand : CoreSuspendingCliktCommand(name = "ls") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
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
    private val tagRegex: String? by option("--tag-regex", help = "Only list tags matching this regular expression")
    private val digest: String? by option(
        "--digest",
        help = "Only list tags pointing to this manifest digest (one request per tag), e.g. the version tags of latest",
    )
    private val targetRaw: String by argument(
        "TARGET",
        help = "Registry host (catalog, e.g. ghcr.io) or repository (tags, e.g. ghcr.io/org/app)",
    )

    override fun help(context: Context): String = "List the repositories of a registry or the tags of a repository."

    override fun helpEpilog(context: Context): String = """
        |**Examples:**
        |
        || Target | Command | Description |
        ||---|---|---|
        || Registry | `kirc ls ghcr.io` | List repositories in registry (with tag counts) |
        || Repository | `kirc ls ghcr.io/org/app` | List newest tags with platforms, size, and layers |
        || Wide | `kirc ls ghcr.io/org/app --wide` | Include labels, annotations, and env vars |
        || Filter | `kirc ls nginx --tag-regex '^1\.27'` | Only tags matching a regular expression |
        || Digest | `kirc ls nginx --digest sha256:...` | The tags pointing to a digest (which version is latest?) |
    """.trimMargin()

    override suspend fun run() {
        val effectiveJson = json || globalConfig().json
        if (effectiveJson && plain) throw UsageError("--json and --plain exclude each other")
        val request = LsRequest(
            target = targetRaw,
            access = registryAccess(auth, tls, cache),
            details = !effectiveJson && !plain,
            wide = wide,
            limit = limit,
            all = all,
            parallelism = parallelism,
            tagRegex = tagRegex,
            digest = digest,
        )
        when (val result = progressView(silent = effectiveJson || plain).track { usageErrors { listTarget(request, it) } }) {
            is LsResult.Catalog -> when {
                effectiveJson -> println(CliJson.encodeToString(CatalogOutput.serializer(), result.output))
                plain -> result.output.repositories.forEach { println(sanitizeForTerminal(it)) }
                else -> CliTables.renderCatalogTable(result.output.registry, result.rows.orEmpty(), wide, result.output.repositories.size)
            }

            is LsResult.Tags -> when {
                effectiveJson -> println(CliJson.encodeToString(ListTagsOutput.serializer(), result.output))
                plain -> result.output.tags.forEach { println(sanitizeForTerminal(it)) }
                else -> CliTables.renderTagsTable(result.output.repository, result.rows.orEmpty(), wide, result.output.tags.size)
            }
        }
    }
}
