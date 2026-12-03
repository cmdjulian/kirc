package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64

/**
 * An OCI content descriptor: a typed, sized and digested reference to a blob or manifest.
 *
 * @property mediaType the media type of the referenced content
 * @property digest the digest of the referenced content
 * @property size the size of the referenced content in bytes
 * @property urls download locations of the content (used by Windows foreign layers), empty if none
 * @property annotations arbitrary metadata, empty if none
 * @property data the content itself, base64 encoded, if embedded (see [decodeData])
 * @property platform the platform of the referenced manifest, set on entries of an image index
 * @property artifactType the artifact type of the referenced manifest, set on entries of an image index
 */
@Serializable
public data class Descriptor @JvmOverloads constructor(
    val mediaType: String,
    val digest: Digest,
    val size: Long,
    val urls: List<String> = emptyList(),
    val annotations: Map<String, String> = emptyMap(),
    val data: String? = null,
    val platform: Platform? = null,
    val artifactType: String? = null,
) {
    /**
     * Decodes the embedded [data] and verifies it against [size] and [digest], or returns `null` if there is none.
     *
     * @throws InvalidManifestException if [data] is not valid base64
     * @throws DigestMismatchException if the decoded data does not match [size] or [digest]
     */
    public fun decodeData(): ByteArray? {
        val encoded = data ?: return null
        val bytes = try {
            Base64.decode(encoded)
        } catch (e: IllegalArgumentException) {
            throw InvalidManifestException("invalid embedded data of $digest: ${e.message}", e)
        }
        val actual = Digest.of(bytes, digest.algorithm)
        if (bytes.size.toLong() != size) {
            throw DigestMismatchException(digest, actual, "size mismatch for $digest: expected $size bytes, got ${bytes.size}")
        }
        if (actual != digest) throw DigestMismatchException(digest, actual)
        return bytes
    }

    /** Whether this descriptor points to a BuildKit attestation manifest (`vnd.docker.reference.type`). */
    public val isAttestation: Boolean
        get() = annotations[Annotations.DOCKER_REFERENCE_TYPE] == Annotations.ATTESTATION_MANIFEST

    public companion object {
        /** The OCI empty descriptor: `{}` of media type [MediaTypes.OCI_EMPTY], with the data embedded. */
        @JvmField
        public val EMPTY: Descriptor = Descriptor(
            mediaType = MediaTypes.OCI_EMPTY,
            digest = Digest.parse("sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a"),
            size = 2,
            data = "e30=",
        )
    }
}
