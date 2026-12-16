package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Descriptor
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
 * kirc keeps verifying: a cached blob is checked against its digest like a downloaded one, a content that does not
 * match fails that read with a [de.cmdjulian.kirc.DigestMismatchException] and is reported to [invalidate]. A
 * download is [committed][Writer.commit] only after its whole content was read and matched the digest; anything else
 * (a read stopped early, a mismatch, an error, a cancellation) [aborts][Writer.abort] it.
 *
 * The methods are called from several threads at once and must be thread-safe. An `IOException` or
 * `RuntimeException` they throw never fails a read: [open] counts as a miss, [writer] as no write, a failing
 * [Writer.write] stops the write; the blob is downloaded as without a cache.
 */
public interface BlobCache {
    /**
     * The cached content of [descriptor], `null` on a miss. [Descriptor.size] is `-1` when the caller does not know the
     * size (the [Descriptor.mediaType] is `application/octet-stream` then too). kirc closes the stream.
     */
    @Throws(IOException::class)
    public fun open(descriptor: Descriptor): InputStream?

    /**
     * Where to store the download of [descriptor], a blob [open] did not have; `null` to not store it (a read-only
     * cache, a blob too large to keep). [Descriptor.size] is the size the registry announced if the caller did not
     * know it, `-1` if neither did.
     */
    @Throws(IOException::class)
    public fun writer(descriptor: Descriptor): Writer?

    /**
     * The content [open] returned for [descriptor] did not match its digest or size: it should not be returned again.
     * The read that found it failed.
     */
    public fun invalidate(descriptor: Descriptor)

    /**
     * Receives the content of one downloaded blob, see [BlobCache.writer]. Exactly one of [commit] and [abort] is
     * called, from the thread that read the blob.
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
