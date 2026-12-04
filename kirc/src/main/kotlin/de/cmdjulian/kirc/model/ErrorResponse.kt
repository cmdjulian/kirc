package de.cmdjulian.kirc.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonElement

/**
 * An error code of the OCI distribution spec, e.g. `MANIFEST_UNKNOWN`.
 *
 * Codes are open: registries may send codes not listed here, they are kept as is.
 *
 * @property value the code as sent by the registry
 */
@Serializable(with = ErrorCodeSerializer::class)
public class ErrorCode(public val value: String) {
    override fun equals(other: Any?): Boolean = other is ErrorCode && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    /** The codes defined by the OCI distribution spec 1.1, plus `UNKNOWN` and `UNAVAILABLE` used by distribution. */
    public companion object {
        /** Blob unknown to registry. */
        @JvmField public val BLOB_UNKNOWN: ErrorCode = ErrorCode("BLOB_UNKNOWN")

        /** Blob upload invalid. */
        @JvmField public val BLOB_UPLOAD_INVALID: ErrorCode = ErrorCode("BLOB_UPLOAD_INVALID")

        /** Blob upload unknown to registry. */
        @JvmField public val BLOB_UPLOAD_UNKNOWN: ErrorCode = ErrorCode("BLOB_UPLOAD_UNKNOWN")

        /** Provided digest did not match uploaded content. */
        @JvmField public val DIGEST_INVALID: ErrorCode = ErrorCode("DIGEST_INVALID")

        /** Manifest references a manifest or blob unknown to registry. */
        @JvmField public val MANIFEST_BLOB_UNKNOWN: ErrorCode = ErrorCode("MANIFEST_BLOB_UNKNOWN")

        /** Manifest invalid. */
        @JvmField public val MANIFEST_INVALID: ErrorCode = ErrorCode("MANIFEST_INVALID")

        /** Manifest unknown to registry. */
        @JvmField public val MANIFEST_UNKNOWN: ErrorCode = ErrorCode("MANIFEST_UNKNOWN")

        /** Invalid repository name. */
        @JvmField public val NAME_INVALID: ErrorCode = ErrorCode("NAME_INVALID")

        /** Repository name not known to registry. */
        @JvmField public val NAME_UNKNOWN: ErrorCode = ErrorCode("NAME_UNKNOWN")

        /** Provided length did not match content length. */
        @JvmField public val SIZE_INVALID: ErrorCode = ErrorCode("SIZE_INVALID")

        /** Authentication required. */
        @JvmField public val UNAUTHORIZED: ErrorCode = ErrorCode("UNAUTHORIZED")

        /** Requested access to the resource is denied. */
        @JvmField public val DENIED: ErrorCode = ErrorCode("DENIED")

        /** The operation is unsupported. */
        @JvmField public val UNSUPPORTED: ErrorCode = ErrorCode("UNSUPPORTED")

        /** Too many requests. */
        @JvmField public val TOOMANYREQUESTS: ErrorCode = ErrorCode("TOOMANYREQUESTS")

        /** Unknown error (distribution). */
        @JvmField public val UNKNOWN: ErrorCode = ErrorCode("UNKNOWN")

        /** Service unavailable (distribution). */
        @JvmField public val UNAVAILABLE: ErrorCode = ErrorCode("UNAVAILABLE")
    }
}

/**
 * One entry of an OCI error response.
 *
 * @property code the error code
 * @property message a human readable message, if any
 * @property detail unstructured, registry specific detail, if any
 */
@Serializable
public data class ErrorDetail @JvmOverloads constructor(
    val code: ErrorCode = ErrorCode.UNKNOWN,
    val message: String? = null,
    val detail: JsonElement? = null,
)

/**
 * The body of an OCI error response: `{"errors":[{"code":"…","message":"…","detail":…}]}`.
 *
 * @property errors the reported errors
 */
@Serializable
public data class ErrorResponse(val errors: List<ErrorDetail> = emptyList()) {
    public companion object {
        /** Parses an error body, or returns `null` if [body] is not an OCI error response with at least one error. */
        @JvmStatic
        public fun parseOrNull(body: ByteArray): ErrorResponse? = parseOrNull(body.decodeToString())

        /** Parses an error body, or returns `null` if [body] is not an OCI error response with at least one error. */
        @JvmStatic
        public fun parseOrNull(body: String): ErrorResponse? = try {
            ModelJson.decodeFromString(serializer(), body).takeIf { it.errors.isNotEmpty() }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

internal object ErrorCodeSerializer : KSerializer<ErrorCode> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("de.cmdjulian.kirc.model.ErrorCode", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ErrorCode): Unit = encoder.encodeString(value.value)

    override fun deserialize(decoder: Decoder): ErrorCode = ErrorCode(decoder.decodeString())
}
