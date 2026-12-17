package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RateLimitedException
import de.cmdjulian.kirc.cli.CatalogOutput
import de.cmdjulian.kirc.cli.CatalogRow
import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.ListTagsOutput
import de.cmdjulian.kirc.cli.TagRow
import de.cmdjulian.kirc.cli.parseRepo
import de.cmdjulian.kirc.cli.platformText
import de.cmdjulian.kirc.cli.runCatchingUnlessCancelled
import de.cmdjulian.kirc.cli.sortTagsNewestFirst
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.Digest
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
import java.util.concurrent.atomic.AtomicInteger

/** The default number of tags or repositories whose metadata `ls` fetches. */
internal const val DEFAULT_LS_LIMIT = 20

/** How many of the newest tags `ls --digest` checks by default (one request each); `--all` checks every tag. */
internal const val DEFAULT_DIGEST_CHECKS = 250

private val ATTACHED_TAG = Regex("^sha256-[0-9a-f]{64}(\\.(sig|att|sbom))?$")

/**
 * Whether [tag] is one that tools attach to an image instead of a version: cosign's `sha256-<hex>.sig`, `.att` and
 * `.sbom` tags and the OCI referrers fallback tag `sha256-<hex>`.
 */
internal fun isAttachedTag(tag: String): Boolean = ATTACHED_TAG.matches(tag)

/** The zero time some tools write as `created` (cosign signatures), shown as no time. */
internal fun creationTime(created: String?): String = created.orEmpty().takeUnless { it.startsWith("0001-01-01") }.orEmpty()

/**
 * Lists the repositories of a registry ([target] without a `/`, e.g. `ghcr.io`) or the tags of a repository
 * (`ghcr.io/org/app`), newest first. With [details] the metadata of the first [limit] entries (all with [all]) is
 * fetched with [parallelism] concurrent requests; [wide] also fetches labels, annotations and env of each entry.
 * [tagRegex] keeps only the tags containing a match (like sync); [digest] keeps only the tags that point to that manifest digest
 * (one HEAD request per remaining tag, newest first, at most [digestChecks] of them, 0 for all), e.g. to find the version
 * tags of `latest`. The tags tools attach to images ([isAttachedTag]) are left out unless [attachedTags].
 */
internal data class LsRequest(
    val target: String,
    val access: RegistryAccess = RegistryAccess(),
    val details: Boolean = false,
    val wide: Boolean = false,
    val limit: Int = DEFAULT_LS_LIMIT,
    val all: Boolean = false,
    val parallelism: Int = DEFAULT_PARALLELISM,
    val tagRegex: String? = null,
    val digest: String? = null,
    val digestChecks: Int = DEFAULT_DIGEST_CHECKS,
    val attachedTags: Boolean = false,
)

/**
 * How far a `--digest` search got: [checked] of the [candidates] newest tags were looked up; when [checked] is less, the
 * older tags were not.
 */
internal data class DigestSearch(val checked: Int, val candidates: Int) {
    /** Whether every candidate tag was checked. */
    val complete: Boolean get() = checked >= candidates

    /** The note for an incomplete search, `null` for a complete one. */
    fun note(): String? = if (complete) {
        null
    } else {
        "checked the newest $checked of $candidates tags for the digest; narrow them with a tag regex or check all of them"
    }
}

/** What `ls` found: the repositories of a registry or the tags of a repository, with their metadata rows if asked for. */
internal sealed interface LsResult {
    /** The repositories of a registry; [rows] holds the metadata of the selected ones (only with `details`). */
    data class Catalog(val output: CatalogOutput, val rows: List<CatalogRow>?) : LsResult

    /**
     * The tags of a repository, newest first; [rows] holds the metadata of the selected ones (only with `details`).
     * [hiddenTags] counts the attached tags ([isAttachedTag]) left out, [digestSearch] how far a digest search got.
     */
    data class Tags(val output: ListTagsOutput, val rows: List<TagRow>?, val hiddenTags: Int = 0, val digestSearch: DigestSearch? = null) :
        LsResult
}

/** Lists the target of [request]. */
internal suspend fun listTarget(request: LsRequest, progress: OperationProgress = OperationProgress.None): LsResult {
    if (request.limit < 0) throw InvalidRequestException("--limit must not be negative")
    if (request.parallelism < 1) throw InvalidRequestException("--parallelism must be at least 1")
    if (request.digestChecks < 0) throw InvalidRequestException("the number of tags to check must not be negative")
    val clean = request.target.removePrefix("docker://").trimEnd('/')
    // like docker: a single name without a dot, a port or `localhost` is a Docker Hub repository (nginx), not a host
    val isRepository = '/' in clean || !(clean.contains('.') || clean.contains(':') || clean == "localhost")
    val registry = if (isRepository) parseRepo(clean).registry else Registry(clean)
    if (!isRepository && (request.tagRegex != null || request.digest != null)) {
        throw InvalidRequestException("--tag-regex and --digest filter the tags of a repository, not the repositories of a registry")
    }
    if (!isRepository && clean.lowercase() in DOCKER_HUB_HOSTS) {
        throw OperationFailedException(
            "Docker Hub does not offer the catalog API, so its repositories cannot be listed\n" +
                "hint: list the tags of a repository instead, e.g. docker.io/library/nginx or nginx",
        )
    }
    val pattern = tagPattern(request.tagRegex)
    val digest = request.digest?.let {
        Digest.parseOrNull(it) ?: throw InvalidRequestException("invalid --digest '$it', expected e.g. sha256:<64 hex digits>")
    }
    return createClient(request.access, listOf(registry)).use { client ->
        val lister = Lister(client, request, pattern, digest, progress)
        if (isRepository) lister.tags(parseRepo(clean)) else lister.catalog(registry)
    }
}

private val DOCKER_HUB_HOSTS = setOf("docker.io", "index.docker.io", "registry-1.docker.io", "registry.hub.docker.com")

private class Lister(
    private val client: SuspendingRegistryClient,
    private val request: LsRequest,
    private val pattern: Regex?,
    private val digest: Digest?,
    private val progress: OperationProgress,
) {
    private val semaphore = Semaphore(request.parallelism)

    /** Runs [row] for each of [items] in parallel, the finished ones counted on the step [text]. */
    private suspend fun <T, R> rows(text: String, items: List<T>, row: suspend (Int, T) -> R): List<R> {
        if (items.isEmpty()) return emptyList()
        progress.step(text)
        val done = AtomicInteger()
        return coroutineScope {
            items.mapIndexed { idx, item ->
                async { semaphore.withPermit { row(idx, item) }.also { progress.advance(done.incrementAndGet(), items.size) } }
            }.awaitAll()
        }
    }

    suspend fun catalog(registry: Registry): LsResult.Catalog {
        progress.step("Listing the repositories of $registry")
        val repos = client.catalog(registry)
        val output = CatalogOutput(registry.value, repos)
        if (!request.details) return LsResult.Catalog(output, null)
        val selected = if (request.all) repos else repos.take(request.limit)
        val rows = rows("Reading ${countOf(selected.size, "repository", "repositories")}", selected) { idx, repoName ->
            catalogRow(registry, idx, repoName)
        }
        return LsResult.Catalog(output, rows)
    }

    suspend fun tags(repo: RepositoryRef): LsResult.Tags {
        progress.step("Listing the tags of $repo")
        val all = sortTagsNewestFirst(client.tags(repo)).filter { pattern?.containsMatchIn(it) ?: true }
        val (attached, versions) = all.partition(::isAttachedTag)
        val listed = if (request.attachedTags) all else versions
        val hidden = if (request.attachedTags) 0 else attached.size
        val (tags, search) = pointingTo(repo, listed)
        val output = ListTagsOutput(repo.toString(), tags)
        if (!request.details) return LsResult.Tags(output, null, hidden, search)
        val selected = if (request.all) tags else tags.take(request.limit)
        val rows = rows("Reading ${countOf(selected.size, "tag", "tags")}", selected) { _, tagName -> tagRow(repo, tagName) }
        return LsResult.Tags(output, rows, hidden, search)
    }

    /** The [tags] of [repo] that point to the requested digest (all of them without one), and how far the search got. */
    private suspend fun pointingTo(repo: RepositoryRef, tags: List<String>): Pair<List<String>, DigestSearch?> {
        val digest = digest ?: return tags to null
        return tagsPointingTo(client, repo, tags, digest, request.parallelism, request.digestChecks, progress)
    }

    private suspend fun catalogRow(registry: Registry, idx: Int, repoName: String): CatalogRow {
        val repoRef = RepositoryRef(registry, Repository(repoName))
        val tags = runCatchingUnlessCancelled { sortTagsNewestFirst(client.tags(repoRef)) }.getOrNull()
        val newest = if (request.wide && !tags.isNullOrEmpty()) tagRow(repoRef, tags.first()) else null
        return CatalogRow(
            index = idx + 1,
            repository = repoName,
            tagCount = tags?.size,
            sampleTags = tags.orEmpty().take(if (request.wide) 6 else 3),
            latestDigest = newest?.digest.orEmpty(),
            latestPlatforms = newest?.platforms.orEmpty(),
            latestSizeBytes = newest?.sizeBytes,
            latestCreated = newest?.created.orEmpty(),
        )
    }

    private suspend fun tagRow(repo: RepositoryRef, tagName: String): TagRow = runCatchingUnlessCancelled {
        val ref = repo.withTag(Tag(tagName))
        val topLevel = client.manifest(ref)
        val index = topLevel.parsed as? ImageIndex
        val resolved = client.images().resolve(ref)
        val manifest = resolved.manifest.parsed as ImageManifest
        val config = resolved.config.parsed
        // a Helm chart, an SBOM, ...: no platform, its kind instead of an empty "/"
        val configPlatform = if (config.os.isBlank() && config.architecture.isBlank()) {
            artifactKind(manifest).id
        } else {
            platformText(config.os, config.architecture, config.variant)
        }
        val platforms = if (index != null) {
            index.manifests.mapNotNull { it.platform }.filter { it.os != "unknown" && it.architecture != "unknown" }
                .joinToString(", ") { platformText(it.os, it.architecture, it.variant) }
                .ifEmpty { configPlatform }
        } else {
            configPlatform
        }
        TagRow(
            tag = tagName,
            digest = topLevel.digest.toString(),
            platforms = platforms,
            sizeBytes = manifest.config.size + manifest.layers.sumOf { it.size },
            layerCount = manifest.layers.size,
            created = creationTime(config.created).ifBlank { creationTime(createdAnnotation(index, manifest)) },
            labels = if (request.wide) config.config?.labels.orEmpty() else emptyMap(),
            annotations = if (request.wide) index?.annotations.orEmpty() + manifest.annotations else emptyMap(),
            env = if (request.wide) config.config?.env.orEmpty() else emptyList(),
        )
    }.getOrElse { e ->
        // a rate limit fails every further row too: stop and say so instead of a table of errors
        if (e is RateLimitedException) throw e
        val reason = describeFailure(e)?.let { "${it.error}: ${it.message}" } ?: e.toString()
        TagRow(tagName, "(error)", "-", null, null, "", error = reason)
    }
}

/** The creation time a chart or other artifact without `created` in its config carries as an annotation, or `""`. */
private fun createdAnnotation(index: ImageIndex?, manifest: ImageManifest): String =
    manifest.annotations[CREATED_ANNOTATION] ?: index?.annotations?.get(CREATED_ANNOTATION).orEmpty()

/** The OCI annotation for when an image or artifact (a Helm chart, ...) was created; used when its config has no `created`. */
private const val CREATED_ANNOTATION = "org.opencontainers.image.created"

private fun countOf(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"

/**
 * The [tags] of [repo] that point to [digest], and how far the search got. The tags are checked in order (newest first
 * as `ls` sorts them), [parallelism] at a time, at most [maxChecks] of them (0: all); a tag that disappeared meanwhile is
 * skipped, every other failure (a rate limit, a denied request) ends the search.
 */
@Suppress("LongParameterList") // the client, what to look for and how
internal suspend fun tagsPointingTo(
    client: SuspendingRegistryClient,
    repo: RepositoryRef,
    tags: List<String>,
    digest: Digest,
    parallelism: Int,
    maxChecks: Int,
    progress: OperationProgress = OperationProgress.None,
): Pair<List<String>, DigestSearch> {
    val candidates = if (maxChecks == 0) tags else tags.take(maxChecks)
    if (candidates.isNotEmpty()) {
        progress.step(
            "Checking ${countOf(candidates.size, "tag", "tags")} for ${digest.toString().take(SHORT_DIGEST)}",
        )
    }
    val matches = ArrayList<String>()
    var checked = 0
    for (window in candidates.chunked(parallelism)) {
        val digests = coroutineScope { window.map { tag -> async { tag to tagDigest(client, repo, tag) } }.awaitAll() }
        checked += window.size
        progress.advance(checked, candidates.size)
        digests.filter { it.second == digest }.mapTo(matches) { it.first }
    }
    return matches to DigestSearch(checked, tags.size)
}

private const val SHORT_DIGEST = 19

/** The manifest digest [tag] of [repo] points to, `null` if the tag no longer exists. */
@Suppress("SwallowedException") // a tag deleted while listing is no match
private suspend fun tagDigest(client: SuspendingRegistryClient, repo: RepositoryRef, tag: String): Digest? = try {
    client.images().manifestDigest(repo.withTag(Tag(tag)))
} catch (e: NotFoundException) {
    null
}
