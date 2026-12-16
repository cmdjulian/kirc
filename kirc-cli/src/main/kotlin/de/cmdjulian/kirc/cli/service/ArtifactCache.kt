package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.Base64

/** Configs and inline caches larger than this are not read. */
private const val MAX_CACHE_CONFIG_BYTES = 16 shl 20

private val cacheJson = Json { ignoreUnknownKeys = true }

/**
 * Reads the BuildKit cache [reference] names: a registry cache (`--cache-to type=registry`, an index or a manifest
 * with a `application/vnd.buildkit.cacheconfig.v0` config) or the inline cache in an image's config
 * (`--cache-to type=inline`); [platform] picks the image of a multi-platform tag.
 */
internal data class ArtifactCacheRequest(val reference: String, val platform: String? = null, val access: RegistryAccess = RegistryAccess())

/**
 * A cache layer: its position in the cache config, the blob digest, size and media type (when the cache or the image
 * lists it), when BuildKit created it and, for an inline cache, whether the image holds it.
 */
@Serializable
internal data class CacheLayer(
    val index: Int,
    val digest: String,
    val size: Long? = null,
    val mediaType: String? = null,
    val createdAt: String? = null,
    val inImage: Boolean? = null,
)

/** The result of `artifact cache`: which cache it is, its records (build steps) and layers. */
@Serializable
internal data class ArtifactCacheOutput(
    val reference: String,
    /** `registry` or `inline`. */
    val kind: String,
    /** The digest of the cache manifest or index, or of the image manifest holding the inline cache. */
    val digest: String,
    val platform: String? = null,
    val records: Int,
    val layers: List<CacheLayer>,
    /** The bytes of the layers whose size is known. */
    val size: Long,
    /** The bytes the inline cache adds to the image config. */
    val configBytes: Long? = null,
)

/** Reads the cache of [request]; an image without an inline cache or another artifact fails with a hint. */
internal suspend fun readCache(request: ArtifactCacheRequest, progress: OperationProgress = OperationProgress.None): ArtifactCacheOutput {
    progress.step("Reading the cache of ${request.reference}")
    // the Docker daemon holds images only; skip the cache probe there, it would export the image twice
    val daemon = parseImageLocation(request.reference) is ImageLocation.DockerDaemonLoc
    val registryCache = if (daemon) {
        null
    } else {
        openContent(request.reference, request.access).use { content ->
            runInterruptibly {
                val root = content.source.root()
                val bytes = content.source.manifest(root)
                val (config, layers) = if (MediaTypes.isIndex(root.mediaType)) {
                    val entries = ImageIndex.parse(bytes).manifests
                    val config = entries.firstOrNull { it.mediaType == BUILDKIT_CACHE_CONFIG } ?: return@runInterruptibly null
                    config to entries.filterNot { it.mediaType == BUILDKIT_CACHE_CONFIG }
                } else {
                    val manifest = ImageManifest.parse(bytes)
                    if (manifest.config.mediaType != BUILDKIT_CACHE_CONFIG) return@runInterruptibly null
                    manifest.config to manifest.layers
                }
                if (config.size >
                    MAX_CACHE_CONFIG_BYTES
                ) {
                    throw OperationFailedException("the cache config of ${request.reference} is too large")
                }
                val text = content.openBlob(config).use { it.readNBytes(MAX_CACHE_CONFIG_BYTES).decodeToString() }
                val name = displayLocation(request.reference)
                cacheOutput(name, "registry", root.digest.toString(), null, parseCacheConfig(text, name), layers)
            }
        }
    }
    if (registryCache != null) return registryCache
    return openImage(request.reference, request.platform, request.access).use { image ->
        val config = cacheJson.parseToJsonElement(image.configBytes.decodeToString()) as? JsonObject
        val inline = (config?.get(INLINE_CACHE_KEY) as? JsonPrimitive)?.content
            ?: throw OperationFailedException(
                "${image.name} has no BuildKit inline cache in its config" +
                    "\nhint: kirc artifact list ${request.reference} shows what is attached to it",
            )
        val decoded = try {
            Base64.getDecoder().decode(inline).decodeToString()
        } catch (_: IllegalArgumentException) {
            throw OperationFailedException("the inline cache of ${image.name} is not base64")
        }
        cacheOutput(
            reference = image.name,
            kind = "inline",
            digest = image.manifestDescriptor.digest.toString(),
            platform = image.platform,
            config = parseCacheConfig(decoded, image.name),
            known = image.manifest.layers,
            inImage = true,
        ).copy(configBytes = inline.length.toLong())
    }
}

/** A cache config: the blob digest of each layer, when it was created, and the number of records. */
private class CacheConfig(val layerBlobs: List<String>, val createdAt: Map<Int, String>, val records: Int)

private fun parseCacheConfig(text: String, name: String): CacheConfig {
    val root = try {
        cacheJson.parseToJsonElement(text) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } ?: throw OperationFailedException("the cache config of $name is not a JSON object")
    val layers = (root["layers"] as? JsonArray).orEmpty().map { layer ->
        ((layer as? JsonObject)?.get("blob") as? JsonPrimitive)?.content.orEmpty()
    }
    val records = (root["records"] as? JsonArray).orEmpty()
    // a layer was created when the first record producing it was
    val createdAt = HashMap<Int, String>()
    for (record in records) {
        for (result in ((record as? JsonObject)?.get("results") as? JsonArray).orEmpty()) {
            val entry = result as? JsonObject ?: continue
            val layer = (entry["layer"] as? JsonPrimitive)?.intOrNull ?: continue
            val created = (entry["createdAt"] as? JsonPrimitive)?.content ?: continue
            createdAt.merge(layer, created) { a, b -> minOf(a, b) }
        }
    }
    return CacheConfig(layers, createdAt, records.size)
}

/** The output for [config]; [known] are the descriptors that name the layers' sizes (the cache's or the image's). */
@Suppress("LongParameterList")
private fun cacheOutput(
    reference: String,
    kind: String,
    digest: String,
    platform: String?,
    config: CacheConfig,
    known: List<Descriptor>,
    inImage: Boolean = false,
): ArtifactCacheOutput {
    val byDigest = known.associateBy { it.digest.toString() }
    val layers = config.layerBlobs.mapIndexed { i, blob ->
        val descriptor = byDigest[blob]
        CacheLayer(
            index = i,
            digest = blob,
            size = descriptor?.size,
            mediaType = descriptor?.mediaType,
            createdAt = config.createdAt[i],
            inImage = if (inImage) descriptor != null else null,
        )
    }
    return ArtifactCacheOutput(reference, kind, digest, platform, config.records, layers, layers.sumOf { it.size ?: 0 })
}
