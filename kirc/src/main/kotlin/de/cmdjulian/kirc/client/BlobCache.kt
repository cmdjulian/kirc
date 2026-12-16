package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.IOException
import java.io.InputStream

/**
 * A cache of blob contents (layers and configs, never manifests) that a [RegistryClient] reads registry blobs
 * through, set with [RegistryClient.Builder.blobCache]. kirc ships no implementation and keeps no state of its own: the
 * application decides where and how long blobs are kept (a directory, a size limit, eviction).
 *
 * Every blob read of the client consults it: [RegistryClient.blob] and [RegistryClient.blobRange], and through them
 * the configs read while resolving a platform and the blobs of every pull, export, copy (referrers included) and
 * Docker daemon load from a registry. A hit ([open] returns a stream) is read instead of downloading the blob; a miss
 * is downloaded and, if [writer] gives a [Writer], its bytes are handed to it as they stream in.
 *
 * **A hit skips the registry entirely**, including its checks that the blob exists in that repository and that the
 * credentials may read it: whoever can ask the client for a digest gets the cached content. Every method gets the
 * repository the blob is read from, so an implementation shared by several users or tenants should key its entries by
 * repository (or at least by registry) and only answer [open] for content that was downloaded from there. A
 * content-addressed cache of a single user may ignore the repository.
 *
 * kirc keeps verifying: a cached blob is checked against its digest like a downloaded one, a content that does not
 * match fails that read with a [de.cmdjulian.kirc.DigestMismatchException] and is reported to [invalidate] (a config
 * read while resolving a platform is then downloaded once more instead). A download is
 * [committed][Writer.commit] only after its whole content was read and matched the digest; anything else (a read
 * stopped early, a mismatch, an error, a cancellation) [aborts][Writer.abort] it.
 *
 * The methods are called from several threads at once and must be thread-safe. An `IOException` or
 * `RuntimeException` they throw never fails a read: [open] counts as a miss, [writer] as no write, a failing
 * [Writer.write] stops the write; the blob is downloaded as without a cache.
 */
public interface BlobCache {
    /**
     * The cached content of [descriptor], read from [repository], `null` on a miss. [Descriptor.size] is `-1` when the
     * caller does not know the size (the [Descriptor.mediaType] is `application/octet-stream` then too); when it is
     * known, a content of another size should be a miss. kirc closes the stream.
     *
     * The stream is also opened for [RegistryClient.blobRange]: kirc skips to the requested offset and reads from
     * there, without verifying the range (as a range read from the registry is not verified either).
     */
    @Throws(IOException::class)
    public fun open(repository: RepositoryRef, descriptor: Descriptor): InputStream?

    /**
     * Where to store the download of [descriptor] from [repository], a blob [open] did not have; `null` to not store
     * it (a read-only cache, a blob too large to keep). [Descriptor.size] is the size the registry announced if the
     * caller did not know it, `-1` if neither did.
     */
    @Throws(IOException::class)
    public fun writer(repository: RepositoryRef, descriptor: Descriptor): Writer?

    /**
     * The content [open] returned for [descriptor] of [repository] did not match its digest or size: it should not be
     * returned again. The read that found it failed (or, for a config read while resolving a platform, is downloaded
     * once more).
     */
    public fun invalidate(repository: RepositoryRef, descriptor: Descriptor)

    /**
     * Receives the content of one downloaded blob, see [BlobCache.writer]. Exactly one of [commit] and [abort] is
     * called. Every call runs on a thread that reads the blob: a stream closed from another thread (a cancelled
     * transfer) is aborted by its reading thread once the running read returns or, if none is running, on a virtual
     * thread kirc starts for it, so closing a stream from outside never waits for the cache.
     */
    public interface Writer {
        /** The next [length] bytes of the blob, from [bytes] at [offset]; the array is reused after the call. */
        @Throws(IOException::class)
        public fun write(bytes: ByteArray, offset: Int, length: Int)

        /** The blob was read to its end and matched its digest: everything written is its complete content. */
        @Throws(IOException::class)
        public fun commit()

        /** The blob was not read completely or did not match: drop what was written. Must not throw. */
        public fun abort()
    }
}
