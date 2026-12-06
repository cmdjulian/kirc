package de.cmdjulian.kirc

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ErrorCode
import de.cmdjulian.kirc.model.ErrorDetail
import de.cmdjulian.kirc.model.Platform
import java.time.Duration

/**
 * Base class of every exception thrown by kirc.
 *
 * The hierarchy is sealed so a `when` over it is exhaustive. Errors reported by a registry over HTTP are
 * [RegistryException]s and carry the HTTP status and the OCI error codes of the response body. Everything else is a
 * direct subclass. `InterruptedException` is never wrapped.
 */
public sealed class KircException(message: String?, cause: Throwable?) : RuntimeException(message, cause)

/**
 * A registry answered with an error status.
 *
 * @property statusCode the HTTP status code of the response
 * @property errors the OCI error entries of the response body, empty if the body had none
 */
public sealed class RegistryException(
    message: String?,
    public val statusCode: Int,
    public val errors: List<ErrorDetail>,
    cause: Throwable?,
) : KircException(message, cause) {
    /** The codes of [errors], in order. */
    public val errorCodes: List<ErrorCode> get() = errors.map { it.code }
}

/** The repository, manifest, tag or blob does not exist (HTTP 404, e.g. `MANIFEST_UNKNOWN`, `BLOB_UNKNOWN`). */
public class NotFoundException @JvmOverloads constructor(
    message: String?,
    statusCode: Int = 404,
    errors: List<ErrorDetail> = emptyList(),
    cause: Throwable? = null,
) : RegistryException(message, statusCode, errors, cause)

/** The registry requires authentication, or rejected the credentials (HTTP 401, `UNAUTHORIZED`). */
public class UnauthorizedException @JvmOverloads constructor(
    message: String?,
    statusCode: Int = 401,
    errors: List<ErrorDetail> = emptyList(),
    cause: Throwable? = null,
) : RegistryException(message, statusCode, errors, cause)

/** The credentials are valid but lack the permission for the operation (HTTP 403, `DENIED`). */
public class DeniedException @JvmOverloads constructor(
    message: String?,
    statusCode: Int = 403,
    errors: List<ErrorDetail> = emptyList(),
    cause: Throwable? = null,
) : RegistryException(message, statusCode, errors, cause)

/**
 * The registry rate limited the request (HTTP 429, `TOOMANYREQUESTS`).
 *
 * @property retryAfter the delay the registry asked for in its `Retry-After` header, if any
 */
public class RateLimitedException @JvmOverloads constructor(
    message: String?,
    statusCode: Int = 429,
    errors: List<ErrorDetail> = emptyList(),
    public val retryAfter: Duration? = null,
    cause: Throwable? = null,
) : RegistryException(message, statusCode, errors, cause)

/** The registry answered with a status that has no more specific exception, e.g. 400, 405 or 5xx. */
public class UnexpectedStatusException @JvmOverloads constructor(
    message: String?,
    statusCode: Int,
    errors: List<ErrorDetail> = emptyList(),
    cause: Throwable? = null,
) : RegistryException(message, statusCode, errors, cause)

/** The connection failed or broke (DNS, TCP, TLS, closed stream). */
public class NetworkException @JvmOverloads constructor(message: String?, cause: Throwable? = null) : KircException(message, cause)

/** A connect, request or idle-read timeout elapsed. */
public class RequestTimeoutException @JvmOverloads constructor(message: String?, cause: Throwable? = null) :
    KircException(message, cause)

/**
 * Content did not match its expected digest or size.
 *
 * @property expected the digest the content was expected to have
 * @property actual the digest the content actually had, `null` if it was rejected before it was complete
 *   (e.g. because it was longer than expected)
 */
public class DigestMismatchException @JvmOverloads constructor(
    public val expected: Digest,
    public val actual: Digest?,
    message: String? = "digest mismatch: expected $expected, got $actual",
) : KircException(message, null)

/** An image archive (`docker save` tarball or OCI layout) is malformed or incomplete. */
public class CorruptArchiveException @JvmOverloads constructor(message: String?, cause: Throwable? = null) :
    KircException(message, cause)

/** An image archive operation failed (e.g. selecting a single image from a multi-image archive or a missing image name). */
public class ArchiveException @JvmOverloads constructor(message: String?, cause: Throwable? = null) : KircException(message, cause)

/**
 * An image has no manifest for the requested platform.
 *
 * @property platform the requested platform, `null` if the platforms were chosen by a
 *   [de.cmdjulian.kirc.model.PlatformMatcher] that does not stand for one platform
 * @property available the platforms the image offers
 */
public class PlatformNotFoundException @JvmOverloads constructor(
    public val platform: Platform?,
    public val available: List<Platform>,
    message: String? = platformNotFound(platform ?: "matching the request", available),
) : KircException(message, null)

/** The message of a [PlatformNotFoundException] for [requested] (a platform or a description of the request). */
internal fun platformNotFound(requested: Any, available: List<Platform>): String =
    "no manifest for platform $requested, available: " + available.joinToString().ifEmpty { "none" }

/**
 * A string is not a valid image reference.
 *
 * @property reference the rejected input
 */
public class InvalidReferenceException @JvmOverloads constructor(public val reference: String, reason: String, cause: Throwable? = null) :
    KircException("invalid reference \"$reference\": $reason", cause)

/** A manifest, index or image config is not valid JSON, has an unsupported media type or misses required fields. */
public class InvalidManifestException @JvmOverloads constructor(message: String?, cause: Throwable? = null) :
    KircException(message, cause)

/**
 * Credentials could not be looked up: a Docker `config.json` is malformed (e.g. an `auth` field that is not base64)
 * or a credential helper failed. Messages never contain secrets.
 */
public class CredentialsException @JvmOverloads constructor(message: String?, cause: Throwable? = null) : KircException(message, cause)
