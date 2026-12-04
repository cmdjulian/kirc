package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.redacted
import java.io.IOException
import java.io.InputStream
import java.net.URI

/**
 * The answer of a registry to `GET /v2/`, see [RegistryClient.ping].
 *
 * @property registry the registry that was pinged
 * @property endpoint the base URI the registry API is served at, e.g. `https://registry-1.docker.io`
 * @property statusCode 200 if the API is open, 401 if it needs authentication
 * @property authSchemes the schemes of the `WWW-Authenticate` challenges in lower case (`bearer`, `basic`), empty if
 *   none were sent
 * @property apiVersion the `Docker-Distribution-API-Version` header, e.g. `registry/2.0`, if sent
 */
public class PingResult internal constructor(
    public val registry: Registry,
    public val endpoint: URI,
    public val statusCode: Int,
    public val authSchemes: List<String>,
    public val apiVersion: String?,
) {
    /** Whether the registry requires authentication for its API. */
    public val requiresAuthentication: Boolean get() = statusCode == 401

    override fun toString(): String =
        "PingResult($registry, $endpoint, status=$statusCode, authSchemes=$authSchemes, apiVersion=$apiVersion)"
}

/**
 * One page of a paginated list, see [RegistryClient.tagPage] and [RegistryClient.catalogPage].
 *
 * @property items the tags or repository names of this page, in registry order
 * @property last the value to pass as `last` to fetch the next page, `null` if this is the last page
 */
public class Page internal constructor(public val items: List<String>, public val last: String?) {
    /** Whether there are more pages after this one. */
    public val hasMore: Boolean get() = last != null

    override fun toString(): String = "Page(${items.size} items, last=$last)"
}

/**
 * The result of pushing a manifest, see [RegistryClient.putManifest].
 *
 * @property digest the digest of the pushed bytes, confirmed by the registry if it sent `Docker-Content-Digest`
 * @property mediaType the media type the manifest was pushed with
 * @property size the size of the manifest in bytes
 * @property subject the `OCI-Subject` header: the registry processed the manifest's `subject` and lists it in its
 *   referrers API. `null` if it did not send the header, in which case a client should maintain the referrers tag
 *   (see the distribution spec) for manifests with a subject.
 */
public class PushedManifest internal constructor(
    public val digest: Digest,
    public val mediaType: String,
    public val size: Long,
    public val subject: Digest?,
) {
    /** A descriptor of the pushed manifest. */
    public fun toDescriptor(): Descriptor = Descriptor(mediaType, digest, size)

    override fun toString(): String = "PushedManifest($digest, $mediaType, $size bytes, subject=$subject)"
}

/**
 * An upload session of a blob, see [RegistryClient.startUpload]. Immutable: every upload call returns the session to
 * continue with.
 *
 * @property repository the repository the blob is uploaded to
 * @property location the absolute URI of the session, as last returned by the registry (it may change after every
 *   request and contain upload state in its query)
 * @property offset the number of bytes the registry has confirmed
 */
public class UploadSession internal constructor(
    public val repository: RepositoryRef,
    public val location: URI,
    public val offset: Long,
) {
    /** The location without its query, which may hold signed upload state. */
    override fun toString(): String = "UploadSession($repository, ${location.redacted()}, offset=$offset)"
}

/**
 * The result of a cross-repository mount, see [RegistryClient.mountBlob].
 *
 * @property digest the digest of the blob
 * @property session `null` if the blob was mounted (201); otherwise the registry declined the mount (202) and opened
 *   an upload session instead, which the caller completes or cancels
 */
public class MountResult internal constructor(public val digest: Digest, public val session: UploadSession?) {
    /** Whether the blob was mounted and nothing needs to be uploaded. */
    public val isMounted: Boolean get() = session == null

    override fun toString(): String = if (isMounted) "MountResult($digest, mounted)" else "MountResult($digest, $session)"
}

/**
 * The result of [RegistryClient.pushBlob].
 *
 * @property digest the digest of the blob
 * @property size the size of the blob in bytes, `-1` if neither the source nor the registry told it
 * @property outcome how the blob got into the repository
 */
public class PushedBlob internal constructor(public val digest: Digest, public val size: Long, public val outcome: Outcome) {
    /** How a blob got into the repository. */
    public enum class Outcome {
        /** The repository already had the blob, nothing was uploaded. */
        EXISTED,

        /** The blob was mounted from another repository of the registry, nothing was uploaded. */
        MOUNTED,

        /** The blob was uploaded. */
        UPLOADED,
    }

    override fun toString(): String = "PushedBlob($digest, $size bytes, $outcome)"
}

/**
 * Reads a blob from a verifying stream, see [RegistryClient.blob]. The stream is closed (and verified) by the client
 * after [read] returns.
 */
public fun interface BlobReader<T> {
    /** Reads [input]; the input must not be used after returning. */
    @Throws(IOException::class)
    public fun read(input: InputStream): T
}
