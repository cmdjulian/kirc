package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.IndexCreateOutput
import de.cmdjulian.kirc.cli.parseRef
import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform

/**
 * Merges the platform manifests of [sources] into one OCI image index at [destination]. [platforms] (empty: all)
 * selects the platforms taken from multi-platform sources. [auth] applies to the destination, [srcAuth] to the
 * sources and [destAuth] wins over [auth], see [SourceDestinationAuth]. The sources are read through [cache] (`null`:
 * none) without adding to it, like a registry to registry copy.
 */
internal data class IndexCreateRequest(
    val destination: String,
    val sources: List<String>,
    val platforms: List<String> = emptyList(),
    val auth: AuthSettings = AuthSettings(),
    val srcAuth: AuthSettings = AuthSettings(),
    val destAuth: AuthSettings = AuthSettings(),
    val insecure: Boolean = false,
    val dryRun: Boolean = false,
    val cache: BlobCache? = null,
)

/** Creates the index of [request] and returns its receipt (with the pushed digest unless a dry run). */
internal suspend fun createIndex(request: IndexCreateRequest, progress: OperationProgress = OperationProgress.None): IndexCreateOutput {
    if (request.sources.isEmpty()) throw InvalidRequestException("index create needs at least one source")
    val dest = parseRef(request.destination.removePrefix("docker://"))
    val sources = request.sources.map { parseRef(it.removePrefix("docker://")) }
    val wanted = request.platforms.map { parsePlatform(it).normalize() }
    if (request.dryRun) {
        return IndexCreateOutput(
            destination = dest.toString(),
            sources = sources.map { it.toString() },
            manifestsCount = sources.size,
            dryRun = true,
        )
    }
    val registries = (sources + dest).map { it.registry }.toSet()
    val credentials = SourceDestinationAuth(request.auth, request.srcAuth, request.destAuth)
    val sourceCredentials = credentials.source(sources.map { it.registry }, dest.registry)
    return registryClient(sourceCredentials, request.insecure, registries, cache = request.cache?.readOnly()).use { srcClient ->
        registryClient(credentials.destination(dest.registry), request.insecure, registries).use { destClient ->
            val (digest, count) = IndexBuilder(srcClient, destClient, dest, progress).build(sources, wanted)
            IndexCreateOutput(
                destination = dest.toString(),
                sources = sources.map { it.toString() },
                digest = digest.toString(),
                manifestsCount = count,
                dryRun = false,
            )
        }
    }
}

private class IndexBuilder(
    private val srcClient: SuspendingRegistryClient,
    private val destClient: SuspendingRegistryClient,
    private val dest: ImageReference,
    private val progress: OperationProgress,
) {
    /** Copies the selected manifests of [sources] next to [dest] and pushes the index: its digest and entry count. */
    suspend fun build(sources: List<ImageReference>, wanted: List<Platform>): Pair<Digest, Int> {
        val descriptors = ArrayList<Descriptor>()
        val origins = HashMap<Platform, Pair<ImageReference, Digest>>()
        // an entry two sources share (an attestation of two tags of one image) is added once
        val added = HashSet<Digest>()
        for (src in sources) {
            progress.step("Resolving $src")
            for (entry in sourceEntries(src, wanted)) {
                if (!claimPlatform(origins, entry, src) || !added.add(entry.digest)) continue
                if (src.repositoryRef != dest.repositoryRef) {
                    progress.transfer("Copying", entry.platform?.toString() ?: src.toString(), finalizing = "writing manifest...")
                    val result = srcClient.images().copy(
                        src.withDigest(entry.digest),
                        dest.repositoryRef.withDigest(entry.digest),
                        destinationClient = destClient,
                        progress = progress::onEvent,
                    )
                    progress.finish("copied", result)
                }
                descriptors += entry
            }
        }
        if (descriptors.isEmpty()) throw InvalidRequestException("no source has a manifest for the selected platforms")
        progress.step("Pushing the index to $dest")
        val indexBytes = ImageIndex(MediaTypes.OCI_INDEX, descriptors).encode()
        val pushed = destClient.putManifest(dest, indexBytes, MediaTypes.OCI_INDEX)
        return pushed.digest to descriptors.size
    }

    /**
     * The index entries [src] contributes: the platform manifests of an index with their own descriptors (and the
     * attestations of the kept ones), or the single image manifest it points to, filtered by [wanted] if not empty.
     */
    private suspend fun sourceEntries(src: ImageReference, wanted: List<Platform>): List<Descriptor> {
        fun selected(platform: Platform) = wanted.isEmpty() || platform.normalize() in wanted
        val root = srcClient.manifest(src)
        val index = root.parsed as? ImageIndex
        if (index == null) {
            val image = srcClient.images().resolve(src)
            return if (selected(image.platform)) listOf(image.descriptor) else emptyList()
        }
        val images = srcClient.images().resolveAll(src).filter { selected(it.platform) }.map { image ->
            index.manifests.firstOrNull { it.digest == image.manifestDigest }?.copy(platform = image.platform) ?: image.descriptor
        }
        val kept = images.map { it.digest.toString() }.toSet()
        val attestations = index.manifests.filter { it.isAttestation && it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] in kept }
        return images + attestations
    }

    /**
     * Records that the platform of [entry] comes from [src] and returns whether [entry] is new. The same manifest from
     * two sources (for example two tags of one image) is kept once; two different manifests of one platform are refused.
     */
    private fun claimPlatform(
        origins: MutableMap<Platform, Pair<ImageReference, Digest>>,
        entry: Descriptor,
        src: ImageReference,
    ): Boolean {
        if (entry.isAttestation) return true
        val key = entry.platform?.normalize() ?: return true
        val previous = origins.putIfAbsent(key, src to entry.digest) ?: return true
        if (previous.second == entry.digest) return false
        throw InvalidRequestException("platform ${key.format()} is in both ${previous.first} and $src")
    }
}
