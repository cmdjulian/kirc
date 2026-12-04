@file:OptIn(ExperimentalSerializationApi::class)

package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidManifestException
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A parsed manifest: an [ImageManifest] or an [ImageIndex], OCI or Docker schema 2.
 *
 * Parsed manifests are a read-only view. Manifests fetched from a registry must be pushed with their original bytes
 * (see [ManifestResponse]), never re-encoded, because re-encoding changes the digest. [encode] is for manifests that
 * kirc builds itself.
 */
public sealed interface Manifest {
    /** The schema version, always `2`. */
    public val schemaVersion: Int

    /** The media type declared in the body, `null` if the body has none (allowed by OCI). */
    public val mediaType: String?

    /** The artifact type of an OCI artifact, `null` for images. */
    public val artifactType: String?

    /** The manifest this one refers to (OCI 1.1 referrers), `null` if none. */
    public val subject: Descriptor?

    /** Arbitrary metadata, empty if none. */
    public val annotations: Map<String, String>

    /** Encodes this manifest as compact JSON. Only for new manifests, see [Manifest]. */
    public fun encode(): ByteArray

    public companion object {
        /**
         * Parses [bytes] as a manifest. The kind is chosen by [mediaType] (e.g. the `Content-Type` header) if it is a
         * known manifest media type, else by the `mediaType` field of the body, else by structure (`manifests` →
         * index, `config` → image manifest). Unknown fields are ignored.
         *
         * @throws InvalidManifestException if [bytes] is not a supported manifest
         */
        @JvmStatic
        public fun parse(bytes: ByteArray, mediaType: String?): Manifest {
            val json = ManifestResponse.parseManifestObject(bytes)
            return ManifestResponse.decodeManifest(json, ManifestResponse.resolveManifestMediaType(mediaType) { json })
        }
    }
}

/**
 * An OCI image manifest or a Docker image manifest v2 schema 2. OCI artifacts (signatures, SBOMs, attestations) are
 * image manifests with an [artifactType] or a config of a non-image media type.
 *
 * @property config the config blob, [Descriptor.EMPTY] for most artifacts
 * @property layers the layers, base layer first
 */
@Serializable
public data class ImageManifest(
    @EncodeDefault override val schemaVersion: Int = 2,
    override val mediaType: String? = null,
    override val artifactType: String? = null,
    val config: Descriptor,
    @EncodeDefault val layers: List<Descriptor> = emptyList(),
    override val subject: Descriptor? = null,
    override val annotations: Map<String, String> = emptyMap(),
) : Manifest {
    /** Creates an image manifest of [mediaType] with [config] and [layers]. */
    public constructor(mediaType: String, config: Descriptor, layers: List<Descriptor>) :
        this(2, mediaType, null, config, layers)

    override fun encode(): ByteArray = ModelJson.encodeToString(serializer(), this).encodeToByteArray()

    public companion object {
        /**
         * Parses [bytes] as an image manifest, ignoring unknown fields. An image index (e.g. what a reference to a
         * multi-platform image, or one Docker built with attestations, points to) is rejected with a message that
         * says so; [Manifest.parse] parses either kind.
         *
         * @throws InvalidManifestException if [bytes] is not a valid image manifest
         */
        @JvmStatic
        public fun parse(bytes: ByteArray): ImageManifest {
            val json = parseJson(bytes, "image manifest")
            if (json is JsonObject && json.isIndex()) {
                throw InvalidManifestException("invalid image manifest: it is an image index (${json.kind()}), not an image manifest")
            }
            return decodeModel(serializer(), json, "image manifest")
        }
    }
}

/**
 * An OCI image index or a Docker manifest list.
 *
 * @property manifests the referenced manifests, usually one per [Descriptor.platform]; required when decoding, so a
 *   body without a `manifests` array is never taken for an empty index
 */
@Serializable
public data class ImageIndex(
    @EncodeDefault override val schemaVersion: Int = 2,
    override val mediaType: String? = null,
    override val artifactType: String? = null,
    val manifests: List<Descriptor>,
    override val subject: Descriptor? = null,
    override val annotations: Map<String, String> = emptyMap(),
) : Manifest {
    /** Creates an image index of [mediaType] with [manifests]. */
    public constructor(mediaType: String, manifests: List<Descriptor>) : this(2, mediaType, null, manifests)

    override fun encode(): ByteArray = ModelJson.encodeToString(serializer(), this).encodeToByteArray()

    public companion object {
        /**
         * Parses [bytes] as an image index, ignoring unknown fields. An image manifest is rejected with a message that
         * says so; [Manifest.parse] parses either kind.
         *
         * @throws InvalidManifestException if [bytes] is not a valid image index
         */
        @JvmStatic
        public fun parse(bytes: ByteArray): ImageIndex {
            val json = parseJson(bytes, "image index")
            if (json is JsonObject && json.isImageManifest()) {
                throw InvalidManifestException("invalid image index: it is an image manifest (${json.kind()}), not an image index")
            }
            return decodeModel(serializer(), json, "image index")
        }
    }
}

/** The `mediaType` of the body, if it has one. */
private fun JsonObject.bodyMediaType(): String? = (this["mediaType"] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.kind(): String = bodyMediaType() ?: "no mediaType"

/** An index by its `mediaType`, or without a known one by structure: `manifests` and no `config`. */
private fun JsonObject.isIndex(): Boolean = bodyMediaType()?.takeIf { it in MediaTypes.MANIFEST_TYPES }?.let(MediaTypes::isIndex)
    ?: (this["manifests"] is JsonArray && this["config"] == null)

/** An image manifest by its `mediaType`, or without a known one by structure: `config` and no `manifests`. */
private fun JsonObject.isImageManifest(): Boolean =
    bodyMediaType()?.takeIf { it in MediaTypes.MANIFEST_TYPES }?.let(MediaTypes::isImageManifest)
        ?: (this["config"] is JsonObject && this["manifests"] == null)
