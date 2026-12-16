package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.SyncOutput
import de.cmdjulian.kirc.cli.SyncTagEntry
import de.cmdjulian.kirc.cli.parseRepo
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import java.nio.file.Path

/** Where `sync` writes: a registry repository, or a directory with one OCI layout per tag. */
internal enum class SyncTransport(val id: String) {
    /** A registry repository. */
    DOCKER("docker"),

    /** A local directory, one OCI layout per tag. */
    OCI("oci"),
}

/**
 * Mirrors all tags of the repository [source] (those matching [tagRegex] if given) to [destination]. [transport]
 * (default: [SyncTransport.OCI] for an `oci:` destination, [SyncTransport.DOCKER] otherwise) must agree with the
 * destination's prefix. [platforms] and [all] select the platforms, [includeReferrers] also copies OCI 1.1 referrers.
 * Blobs are read through [cache] like a copy does (`null`: `--no-cache`): added to it for an OCI destination, for a
 * registry only with [cacheRegistryCopy]; [includeReferrers] bypasses it.
 */
internal data class SyncRequest(
    val source: String,
    val destination: String,
    val transport: SyncTransport? = null,
    val tagRegex: String? = null,
    val platforms: List<String> = emptyList(),
    val all: Boolean = false,
    val includeReferrers: Boolean = false,
    val parallelism: Int = DEFAULT_PARALLELISM,
    val srcAccess: RegistryAccess = RegistryAccess(),
    val destAccess: RegistryAccess = RegistryAccess(),
    val authfile: Path? = null,
    val dryRun: Boolean = false,
    val cache: BlobCache? = null,
    val cacheRegistryCopy: Boolean = false,
)

/** Syncs the repository of [request], reporting each transfer to [progress]. */
internal suspend fun syncRepository(request: SyncRequest, progress: OperationProgress = OperationProgress.None): SyncOutput {
    val transport = resolveTransport(request)
    if (request.includeReferrers && transport != SyncTransport.DOCKER) {
        throw InvalidRequestException("--include-referrers needs --dest docker, OCI layouts hold no referrers")
    }
    val filter = platformFilter(request.platforms, request.all)
    val srcRepo = parseRepo(request.source.removePrefix("docker://"))
    return createClient(request.srcAccess, listOf(srcRepo.registry), request.authfile, request.parallelism).use { srcClient ->
        val tagPattern = tagPattern(request.tagRegex)
        progress.step("Listing the tags of $srcRepo")
        val allTags = srcClient.tags(srcRepo)
        val tags = if (tagPattern != null) allTags.filter { tagPattern.containsMatchIn(it) } else allTags
        val sync = Sync(request, transport, srcClient, srcRepo, filter, progress)
        val entries = if (request.dryRun) tags.map(sync::planned) else sync.run(tags)
        SyncOutput(source = request.source, destination = request.destination, dryRun = request.dryRun, tags = entries)
    }
}

/** The transport of [request]; a transport that contradicts the destination's prefix is refused. */
private fun resolveTransport(request: SyncRequest): SyncTransport {
    val prefixed = when {
        request.destination.startsWith("oci:") -> SyncTransport.OCI
        request.destination.startsWith("docker://") -> SyncTransport.DOCKER
        else -> null
    }
    val requested = request.transport
    if (requested != null && prefixed != null && requested != prefixed) {
        throw InvalidRequestException("--dest ${requested.id} contradicts the destination ${request.destination}")
    }
    return requested ?: prefixed ?: SyncTransport.DOCKER
}

private class Sync(
    private val request: SyncRequest,
    private val transport: SyncTransport,
    private val srcClient: SuspendingRegistryClient,
    private val srcRepo: RepositoryRef,
    private val filter: PlatformFilter,
    private val progress: OperationProgress,
) {
    /** How the blobs of the source are read through the blob cache, see [SyncRequest]; `null` for none. */
    private val cache: CacheUse? = request.cache?.takeUnless { request.includeReferrers }?.let { cache ->
        CacheUse(cache, write = transport == SyncTransport.OCI || request.cacheRegistryCopy)
    }

    /** The entry of [tag] in a dry run: where it would be synced to, as the real sync reports it. */
    fun planned(tag: String): SyncTagEntry {
        val destination = when (transport) {
            SyncTransport.DOCKER -> destinationRepository().withTag(Tag(tag)).toString()
            SyncTransport.OCI -> ociDestination(tag).toString()
        }
        return SyncTagEntry(tag = tag, source = srcRepo.withTag(Tag(tag)).toString(), destination = destination)
    }

    suspend fun run(tags: List<String>): List<SyncTagEntry> = when (transport) {
        SyncTransport.DOCKER -> {
            val destRepo = destinationRepository()
            createClient(request.destAccess, listOf(destRepo.registry), request.authfile, request.parallelism).use { destClient ->
                tags.map { tagName ->
                    val srcRef = srcRepo.withTag(Tag(tagName))
                    val destRef = destRepo.withTag(Tag(tagName))
                    progress.transfer("Syncing", tagName, finalizing = "writing manifest...")
                    // without --cache, the cache is only read: worth it only when it holds a blob of the tag
                    val throughCache = cache?.takeIf { it.write || cacheHoldsAnyBlob(srcClient, srcRef, it.cache, filter) }
                    val result = throughCache?.let {
                        CachedRegistryTransfer(srcClient, srcRef, it, progress).push(destClient, destRef, filter, request.parallelism)
                    } ?: srcClient.images().copy(
                        srcRef,
                        destRef,
                        platforms = filter,
                        parallelism = request.parallelism,
                        referrers = request.includeReferrers,
                        destinationClient = destClient,
                        progress = progress::onEvent,
                    )
                    progress.finish("synced $tagName", result)
                    SyncTagEntry(
                        tagName,
                        srcRef.toString(),
                        destRef.toString(),
                        result.manifests.size,
                        result.blobs.size,
                        result.transferredBytes,
                    )
                }
            }
        }

        SyncTransport.OCI -> tags.map { tagName ->
            val srcRef = srcRepo.withTag(Tag(tagName))
            val targetDir = ociDestination(tagName)
            progress.transfer("Syncing", tagName, finalizing = "writing layout...")
            val result = cache?.let {
                CachedRegistryTransfer(srcClient, srcRef, it, progress).pull(ImageSink.ociLayout(targetDir), filter, request.parallelism)
            } ?: srcClient.images().pull(
                srcRef,
                targetDir,
                platforms = filter,
                parallelism = request.parallelism,
                progress = progress::onEvent,
            )
            progress.finish("synced $tagName", result)
            SyncTagEntry(
                tagName,
                srcRef.toString(),
                targetDir.toString(),
                result.manifests.size,
                result.blobs.size,
                result.transferredBytes,
            )
        }
    }

    private fun destinationRepository(): RepositoryRef = parseRepo(request.destination.removePrefix("docker://"))

    /** One OCI layout per tag below the destination directory. */
    private fun ociDestination(tag: String): Path = Path.of(request.destination.removePrefix("oci:")).resolve(tag)
}

/** The `--tag-regex` [raw] as a pattern a tag must contain a match of (like sync and ls), `null` for none. */
internal fun tagPattern(raw: String?): Regex? = raw?.let {
    @Suppress("SwallowedException")
    try {
        Regex(it)
    } catch (e: IllegalArgumentException) {
        throw InvalidRequestException("invalid --tag-regex: ${e.message}")
    }
}
