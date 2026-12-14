package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.transport.isHeaderValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A manifest exactly as received: its bytes, its media type and its digest, with a lazily [parsed] view.
 *
 * The bytes are never re-encoded, so pushing them again keeps the digest. Manifests larger than [MAX_SIZE] are
 * rejected.
 *
 * @property contentType the media type the content was received with (e.g. the `Content-Type` header), if any
 * @property digest the digest of the bytes
 */
public class ManifestResponse private constructor(
    bytes: ByteArray,
    public val contentType: String?,
    public val digest: Digest,
    verify: Boolean,
) {
    private val content: ByteArray = checkSize(bytes, "manifest").copyOf()

    init {
        if (verify) verifyDigest(content, digest)
    }

    /**
     * Creates a response for [bytes] with a known [digest], e.g. from the `Docker-Content-Digest` header or the
     * reference.
     *
     * @throws InvalidManifestException if [bytes] is larger than [MAX_SIZE]
     * @throws DigestMismatchException if [bytes] do not match [digest]
     */
    public constructor(bytes: ByteArray, contentType: String?, digest: Digest) : this(bytes, contentType, digest, true)

    /**
     * Creates a response for [bytes], computing the sha256 digest.
     *
     * @throws InvalidManifestException if [bytes] is larger than [MAX_SIZE]
     */
    public constructor(bytes: ByteArray, contentType: String?) :
        this(bytes, contentType, Digest.of(checkSize(bytes, "manifest")), false)

    /** The size of the manifest in bytes. */
    public val size: Int get() = content.size

    /** Returns a copy of the manifest bytes. */
    public fun bytes(): ByteArray = content.copyOf()

    /** The manifest as UTF-8 text. */
    public fun text(): String = content.decodeToString()

    internal val rawBytes: ByteArray get() = content

    private val json: JsonObject by lazy { parseManifestObject(content) }

    /**
     * The effective media type: [contentType] (without parameters) if it is a known manifest media type, else the
     * `mediaType` field of the body, else the type sniffed from the structure (`manifests` → [MediaTypes.OCI_INDEX],
     * `config` → [MediaTypes.OCI_MANIFEST]).
     *
     * @throws InvalidManifestException if the body is not a JSON object or the type cannot be determined
     */
    public val mediaType: String by lazy { resolveManifestMediaType(contentType) { json } }

    /**
     * The parsed manifest, chosen by [mediaType] and falling back to the structure for unknown media types.
     *
     * @throws InvalidManifestException if the manifest is not valid or of an unsupported media type (schema 1)
     */
    public val parsed: Manifest by lazy { decodeManifest(json, mediaType) }

    /**
     * Whether the manifest is an image index or manifest list, decided by [mediaType] (and the structure for unknown
     * media types) without decoding the whole manifest.
     *
     * @throws InvalidManifestException if the body is not a JSON object or the type cannot be determined
     */
    public val isIndex: Boolean
        get() = MediaTypes.isIndex(mediaType) ||
            (!MediaTypes.isImageManifest(mediaType) && mediaType !in UNSUPPORTED_TYPES && sniffManifestType(json) == MediaTypes.OCI_INDEX)

    override fun toString(): String = "ManifestResponse(contentType=$contentType, digest=$digest, size=$size)"

    public companion object {
        /** Manifests and configs larger than this (4 MiB) are rejected, like distribution and containerd do. */
        public const val MAX_SIZE: Int = 4 * 1024 * 1024

        private val UNSUPPORTED_TYPES = setOf(MediaTypes.DOCKER_MANIFEST_V1, MediaTypes.DOCKER_MANIFEST_V1_SIGNED)

        internal fun parseManifestObject(bytes: ByteArray): JsonObject =
            parseJson(bytes, "manifest") as? JsonObject ?: throw InvalidManifestException("manifest is not a JSON object")

        /** See [mediaType]; [json] is only evaluated if [contentType] is not a known manifest media type. */
        internal fun resolveManifestMediaType(contentType: String?, json: () -> JsonObject): String {
            val header = contentType?.substringBefore(';')?.trim()?.lowercase()
            if (header != null && (header in MediaTypes.MANIFEST_TYPES || header in UNSUPPORTED_TYPES)) return header
            val body = json()
            val declared = (body["mediaType"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return sniffManifestType(body)
            // it becomes the Content-Type of a push or copy: a value no header can carry is a broken manifest
            if (!isHeaderValue(declared)) throw InvalidManifestException("manifest mediaType contains characters not allowed in a header")
            return declared
        }

        /** Decodes [json] as the manifest kind of [mediaType], by structure for unknown media types. */
        internal fun decodeManifest(json: JsonObject, mediaType: String): Manifest = when {
            mediaType in UNSUPPORTED_TYPES -> throw InvalidManifestException("unsupported manifest media type $mediaType")
            MediaTypes.isIndex(mediaType) -> decodeModel(ImageIndex.serializer(), json, "image index")
            MediaTypes.isImageManifest(mediaType) -> decodeModel(ImageManifest.serializer(), json, "image manifest")
            sniffManifestType(json) == MediaTypes.OCI_INDEX -> decodeModel(ImageIndex.serializer(), json, "image index")
            else -> decodeModel(ImageManifest.serializer(), json, "image manifest")
        }

        private fun sniffManifestType(json: JsonObject): String = when {
            json["manifests"] is JsonArray -> MediaTypes.OCI_INDEX
            json["config"] is JsonObject -> MediaTypes.OCI_MANIFEST
            (json["schemaVersion"] as? JsonPrimitive)?.content == "1" -> MediaTypes.DOCKER_MANIFEST_V1
            else -> throw InvalidManifestException("cannot determine the manifest type: neither manifests nor config")
        }
    }
}

/** Rejects [bytes] larger than [ManifestResponse.MAX_SIZE]. */
internal fun checkSize(bytes: ByteArray, what: String): ByteArray {
    if (bytes.size > ManifestResponse.MAX_SIZE) {
        throw InvalidManifestException("$what too large: ${bytes.size} bytes, at most ${ManifestResponse.MAX_SIZE} are allowed")
    }
    return bytes
}

/** Verifies that [bytes] have [digest]. */
internal fun verifyDigest(bytes: ByteArray, digest: Digest) {
    val actual = Digest.of(bytes, digest.algorithm)
    if (actual != digest) throw DigestMismatchException(digest, actual)
}
