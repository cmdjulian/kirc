package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.platformNotFound
import java.util.concurrent.ConcurrentHashMap

/** A manifest or index of an [ImageGraph] with its original bytes. */
internal class ManifestNode(val descriptor: Descriptor, val bytes: ByteArray)

/**
 * Everything a transfer moves: the [manifests] (children first, the [root] last) and the distinct [blobs] (configs
 * and layers, without non-distributable layers, which registries do not store).
 */
internal class ImageGraph(val root: Descriptor, val manifests: List<ManifestNode>, val blobs: List<Descriptor>)

/** Reads manifests and configs for a [Resolver]; implementations verify what they return. */
internal interface ContentReader {
    fun manifest(descriptor: Descriptor): ManifestResponse

    fun config(descriptor: Descriptor): ConfigResponse
}

/** Reads from [repository] through [client]. */
internal class RegistryReader(private val client: RegistryClient, private val repository: RepositoryRef) : ContentReader {
    override fun manifest(descriptor: Descriptor): ManifestResponse {
        val response = client.manifest(repository.withDigest(descriptor.digest))
        // the registry's Content-Type may be missing or generic; the descriptor knows the type
        return if (isKnownManifestType(response.contentType)) {
            response
        } else {
            ManifestResponse(
                response.rawBytes,
                descriptor.mediaType,
                descriptor.digest,
            )
        }
    }

    override fun config(descriptor: Descriptor): ConfigResponse {
        descriptor.decodeData()?.let { return ConfigResponse(it, descriptor.digest) }
        checkConfigSize(descriptor)
        val bytes = client.blob(repository, descriptor.digest) { it.readNBytes(ManifestResponse.MAX_SIZE + 1) }
        return ConfigResponse(bytes, descriptor.digest)
    }
}

/** Reads from an [ImageSource]. */
internal class SourceReader(private val source: ImageSource) : ContentReader {
    override fun manifest(descriptor: Descriptor): ManifestResponse =
        ManifestResponse(source.manifest(descriptor), descriptor.mediaType, descriptor.digest)

    override fun config(descriptor: Descriptor): ConfigResponse {
        descriptor.decodeData()?.let { return ConfigResponse(it, descriptor.digest) }
        checkConfigSize(descriptor)
        val bytes = source.blob(descriptor).open(0).use { it.readNBytes(ManifestResponse.MAX_SIZE + 1) }
        return ConfigResponse(bytes, descriptor.digest)
    }
}

private fun checkConfigSize(descriptor: Descriptor) {
    if (descriptor.size > ManifestResponse.MAX_SIZE) {
        throw InvalidManifestException(
            "config ${descriptor.digest} too large: ${descriptor.size} bytes, at most ${ManifestResponse.MAX_SIZE} are allowed",
        )
    }
}

private fun isKnownManifestType(contentType: String?): Boolean =
    contentType?.substringBefore(';')?.trim()?.lowercase() in MediaTypes.MANIFEST_TYPES

/** One platform image of an index. */
internal class Candidate(val descriptor: Descriptor, val platform: Platform)

/**
 * Resolves platforms and builds [ImageGraph]s, reading through [reader] and caching what it read, so a manifest or
 * config is fetched at most once.
 */
internal class Resolver(private val reader: ContentReader) {
    private val manifests = ConcurrentHashMap<Digest, ManifestResponse>()
    private val configs = ConcurrentHashMap<Digest, ConfigResponse>()

    fun manifest(descriptor: Descriptor): ManifestResponse = manifests.getOrPut(descriptor.digest) { reader.manifest(descriptor) }

    fun config(descriptor: Descriptor): ConfigResponse = configs.getOrPut(descriptor.digest) { reader.config(descriptor) }

    /** The config read so far for [digest], `null` if it was not read. */
    fun cachedConfig(digest: Digest): ConfigResponse? = configs[digest]

    /** The content of blob [descriptor] if it is a config that was read already, `null` otherwise. */
    fun cachedBlob(descriptor: Descriptor): BlobSource? = configs[descriptor.digest]?.let { BlobSource.of(it.rawBytes) }

    /** Remembers [manifest] (e.g. the root fetched by tag). */
    fun remember(manifest: ManifestResponse) {
        manifests[manifest.digest] = manifest
    }

    // ---------------------------------------------------------------------------------------------------- platforms

    /**
     * The image manifests of [index], nested indexes flattened, without attestation manifests (BuildKit's
     * `vnd.docker.reference.type`, `unknown/unknown`) and artifacts. Entries without platform get the platform of
     * their config, like containerd does.
     */
    fun candidates(index: ManifestResponse): List<Candidate> = ArrayList<Candidate>().also { collect(index, 0, it, null) }

    /** Like [candidates], also collecting the attestation manifests of every level into [attestations]. */
    private fun collect(index: ManifestResponse, depth: Int, into: MutableList<Candidate>, attestations: MutableList<Descriptor>?) {
        if (depth > MAX_DEPTH) throw InvalidManifestException("image indexes nested deeper than $MAX_DEPTH levels at ${index.digest}")
        val parsed =
            index.parsed as? ImageIndex ?: throw InvalidManifestException("${index.digest} is not an image index")
        for (entry in parsed.manifests) {
            val platform = entry.platform
            when {
                isAttestation(entry) -> attestations?.add(entry)

                entry.artifactType != null -> Unit

                MediaTypes.isIndex(entry.mediaType) -> collect(manifest(entry), depth + 1, into, attestations)

                MediaTypes.isImageManifest(entry.mediaType) -> {
                    val actual = platform ?: platformOf(entry) ?: continue
                    // an attestation without platform and annotation shows itself by its config's unknown/unknown
                    if (isUnknown(actual)) {
                        attestations?.add(entry)
                        continue
                    }
                    into += Candidate(if (platform == null) entry.copy(platform = actual) else entry, actual)
                }
            }
        }
    }

    private fun isAttestation(entry: Descriptor): Boolean = entry.isAttestation || entry.platform?.let(::isUnknown) == true

    private fun isUnknown(platform: Platform): Boolean = platform.os == UNKNOWN && platform.architecture == UNKNOWN

    /** The platform of the config of image manifest [entry], `null` if it is no image (e.g. an artifact). */
    private fun platformOf(entry: Descriptor): Platform? {
        val manifest = manifest(entry)
        val image = manifest.parsed as? ImageManifest ?: return null
        if (image.config.mediaType != MediaTypes.OCI_CONFIG && image.config.mediaType != MediaTypes.DOCKER_CONFIG) return null
        val platform = config(image.config).parsed.platform
        return platform.takeIf { it.os.isNotEmpty() && it.architecture.isNotEmpty() }
    }

    /** The candidate of [candidates] [filter] prefers; throws [PlatformNotFoundException] if none matches. */
    fun select(candidates: List<Candidate>, filter: PlatformFilter): Candidate {
        val matcher = filter.matcher!!
        val best =
            matcher.select(candidates.map { it.platform }) ?: throw notFound(filter, candidates.map { it.platform })
        return candidates.first { it.platform == best }
    }

    /** The platform image of [root] (what [reference] points to) [filter] picks, with its config. */
    fun resolve(reference: ImageReference, root: ManifestResponse, filter: PlatformFilter): ResolvedImage {
        if (!root.isIndex) {
            val config = config(imageOf(root).config)
            val platform = config.parsed.platform
            if (filter.strict && filter.matcher?.matches(platform) == false) throw notFound(filter, listOf(platform))
            return ResolvedImage(reference, null, root, config, platform)
        }
        val chosen = select(candidates(root), filter)
        return image(reference, root, chosen)
    }

    /** The [ResolvedImage] of [candidate] of index [root]. */
    fun image(reference: ImageReference, root: ManifestResponse, candidate: Candidate): ResolvedImage {
        val manifest = manifest(candidate.descriptor)
        return ResolvedImage(reference, root, manifest, config(imageOf(manifest).config), candidate.platform)
    }

    /** Throws [PlatformNotFoundException] if the image manifest [root] does not match a strict [filter]. */
    private fun checkPlatform(root: ManifestResponse, filter: PlatformFilter) {
        val platform = config(imageOf(root).config).parsed.platform
        if (filter.strict && filter.matcher?.matches(platform) == false) throw notFound(filter, listOf(platform))
    }

    private fun imageOf(manifest: ManifestResponse): ImageManifest = manifest.parsed as? ImageManifest
        ?: throw InvalidManifestException("${manifest.digest} is not an image manifest")

    // ------------------------------------------------------------------------------------------------------- graphs

    /** The graph of [root] ([rootDescriptor]) restricted to [filter]. */
    fun graph(rootDescriptor: Descriptor, root: ManifestResponse, filter: PlatformFilter): ImageGraph {
        remember(root)
        val builder = GraphBuilder()
        if (!root.isIndex || filter.mode == PlatformFilter.Mode.ALL) {
            if (!root.isIndex && filter.mode != PlatformFilter.Mode.ALL) checkPlatform(root, filter)
            builder.addAll(rootDescriptor, 0)
            return builder.build(rootDescriptor)
        }
        if (filter.mode == PlatformFilter.Mode.SINGLE) {
            val chosen = select(candidates(root), filter)
            builder.addAll(chosen.descriptor, 0)
            return builder.build(chosen.descriptor)
        }
        val attestations = ArrayList<Descriptor>()
        val all = ArrayList<Candidate>().also { collect(root, 0, it, attestations) }
        val matcher = filter.matcher!!
        val selected = all.filter { matcher.matches(it.platform) }
        if (selected.isEmpty()) throw notFound(filter, all.map { it.platform })
        if (selected.size == all.size) {
            builder.addAll(rootDescriptor, 0)
            return builder.build(rootDescriptor)
        }
        // A subset: a new index of the selected images and the attestations that belong to them.
        val digests = selected.map { it.descriptor.digest.toString() }.toSet()
        val kept = attestations.filter { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] in digests }
        (val artifactType, val annotations) = root.parsed as ImageIndex
        val entries = (selected.map { it.descriptor } + kept).distinctBy { it.digest }
        entries.forEach { builder.addAll(it, 0) }
        val bytes = ImageIndex(2, root.mediaType, artifactType, entries, null, annotations).encode()
        val descriptor = Descriptor(root.mediaType, Digest.of(bytes), bytes.size.toLong())
        builder.add(ManifestNode(descriptor, bytes))
        return builder.build(descriptor)
    }

    private inner class GraphBuilder {
        private val nodes = LinkedHashMap<Digest, ManifestNode>()
        private val blobs = LinkedHashMap<Digest, Descriptor>()

        fun add(node: ManifestNode) {
            nodes.putIfAbsent(node.descriptor.digest, node)
        }

        /** Adds the manifest [descriptor] and everything it refers to, children first. */
        fun addAll(descriptor: Descriptor, depth: Int) {
            if (descriptor.digest in nodes) return
            if (depth >
                MAX_DEPTH
            ) {
                throw InvalidManifestException("image indexes nested deeper than $MAX_DEPTH levels at ${descriptor.digest}")
            }
            val manifest = manifest(descriptor)
            when (val parsed = manifest.parsed) {
                is ImageIndex -> parsed.manifests.forEach { addAll(it, depth + 1) }

                is ImageManifest -> (listOf(parsed.config) + parsed.layers)
                    .filterNot { MediaTypes.isNonDistributable(it.mediaType) }
                    .forEach { blobs.putIfAbsent(it.digest, it.copy(urls = emptyList(), platform = null)) }
            }
            // the descriptor's media type wins over a missing or generic Content-Type
            add(
                ManifestNode(
                    Descriptor(
                        manifest.mediaType,
                        descriptor.digest,
                        manifest.size.toLong(),
                        platform = descriptor.platform,
                    ),
                    manifest.rawBytes,
                ),
            )
        }

        fun build(root: Descriptor): ImageGraph {
            val rootNode = nodes.remove(root.digest) ?: error("root ${root.digest} not in the graph")
            val rootDescriptor = Descriptor(
                rootNode.descriptor.mediaType,
                root.digest,
                rootNode.bytes.size.toLong(),
                annotations = root.annotations,
                platform = root.platform,
            )
            return ImageGraph(
                rootDescriptor,
                nodes.values.toList() + ManifestNode(rootDescriptor, rootNode.bytes),
                blobs.values.toList(),
            )
        }
    }

    companion object {
        private const val MAX_DEPTH = 8
        private const val UNKNOWN = "unknown"

        fun notFound(filter: PlatformFilter, available: List<Platform>): PlatformNotFoundException = PlatformNotFoundException(
            filter.requested,
            available,
            platformNotFound(filter.requested ?: filter.matcher!!, available),
        )
    }
}
