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
import de.cmdjulian.kirc.cli.service.DEFAULT_DIGEST_CHECKS
import de.cmdjulian.kirc.cli.service.DEFAULT_LS_LIMIT
import de.cmdjulian.kirc.cli.service.LsRequest
import de.cmdjulian.kirc.cli.service.LsResult
import de.cmdjulian.kirc.cli.service.listTarget
import de.cmdjulian.kirc.cli.service.plural

internal class LsCommand : CoreSuspendingCliktCommand(name = "ls") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val json: Boolean by option("--json", help = "Output JSON (Skopeo list-tags format)").flag()
    private val plain: Boolean by option("-1", "--plain", help = "Output one entry per line (no metadata fetches)").flag()
    private val wide: Boolean by option("-w", "--wide", help = "Include labels, annotations, and env vars in table output").flag()
    private val limit: Int by option("--limit", help = "Maximum tags to fetch metadata for in table mode").int().default(DEFAULT_LS_LIMIT)
    private val all: Boolean by option(
        "--all",
        help = "Fetch metadata for all tags (overrides --limit); with --digest check every tag, not only the newest $DEFAULT_DIGEST_CHECKS",
    ).flag()
    private val attachedTags: Boolean by option(
        "--attached-tags",
        help = "Also list the sha256-<digest>[.sig|.att|.sbom] tags cosign and the referrers fallback attach to images",
    ).flag()
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum concurrent tag metadata fetches",
    ).int().default(DEFAULT_PARALLELISM)
    private val tagRegex: String? by option("--tag-regex", help = "Only list tags matching this regular expression")
    private val digest: String? by option(
        "--digest",
        help = "Only list tags pointing to this manifest digest (one request per tag, the newest $DEFAULT_DIGEST_CHECKS unless --all), " +
            "e.g. the version tags of latest",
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
            digestChecks = if (all) 0 else DEFAULT_DIGEST_CHECKS,
            attachedTags = attachedTags,
        )
        when (val result = progressView(silent = effectiveJson || plain).track { usageErrors { listTarget(request, it) } }) {
            is LsResult.Catalog -> when {
                effectiveJson -> println(CliJson.encodeToString(CatalogOutput.serializer(), result.output))
                plain -> result.output.repositories.forEach { println(sanitizeForTerminal(it)) }
                else -> CliTables.renderCatalogTable(result.output.registry, result.rows.orEmpty(), wide, result.output.repositories.size)
            }

            is LsResult.Tags -> {
                when {
                    effectiveJson -> println(CliJson.encodeToString(ListTagsOutput.serializer(), result.output))
                    plain -> result.output.tags.forEach { println(sanitizeForTerminal(it)) }
                    else -> CliTables.renderTagsTable(result.output.repository, result.rows.orEmpty(), wide, result.output.tags.size)
                }
                // on stderr, so --json and --plain output stays the list itself; -q keeps only the warning that a digest
                // search stopped early
                tagNotes(result, quiet = globalConfig().quiet).forEach { System.err.println(it) }
            }
        }
    }
}

/**
 * The notes under a tag list: the attached tags left out (not with [quiet]), a digest search that did not check every
 * tag.
 */
internal fun tagNotes(result: LsResult.Tags, quiet: Boolean = false): List<String> = listOfNotNull(
    result.hiddenTags.takeIf { it > 0 && !quiet }?.let {
        "note: ${plural(it, "sha256-* signature, attestation or referrer tag", "sha256-* signature, attestation and referrer tags")} " +
            "not listed (--attached-tags lists them)"
    },
    result.digestSearch?.note()?.let { "note: $it (--tag-regex, --all)" },
)
