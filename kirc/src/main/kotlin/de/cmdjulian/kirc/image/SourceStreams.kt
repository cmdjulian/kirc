package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The blobs of a copy: configs from the [resolver]'s cache, everything else as verifying blob streams of the source
 * registry. Remembers the failure a source stream threw, so the copy reports it instead of the broken upload it
 * caused, and closes what is left open after each blob.
 */
internal class SourceStreams(private val client: RegistryClient, private val repository: RepositoryRef, private val resolver: Resolver) :
    BlobProvider {
    private val open = ConcurrentHashMap<Digest, ConcurrentLinkedQueue<InputStream>>()
    private val failures = ConcurrentHashMap<Digest, KircException>()

    /**
     * The whole blob is a verifying stream; a part (a chunk of a chunked upload, or a retry from an offset) is
     * requested with `Range` and not verified by the client, the destination verifies the digest of the whole blob
     * when the upload completes.
     */
    override fun open(descriptor: Descriptor): BlobSource = resolver.cachedBlob(descriptor) ?: BlobSource.ranged(
        { offset, length ->
            failures.remove(descriptor.digest)
            val input = try {
                if (offset == 0L && (length == null || length == descriptor.size)) {
                    client.blob(repository, descriptor.digest)
                } else {
                    client.blobRange(repository, descriptor.digest, offset, length)
                }
            } catch (e: KircException) {
                failures.putIfAbsent(descriptor.digest, e)
                throw e
            }
            val stream = Recording(descriptor.digest, input)
            open.computeIfAbsent(descriptor.digest) { ConcurrentLinkedQueue() } += stream
            stream
        },
        descriptor.size,
        descriptor.digest,
    )

    override fun release(descriptor: Descriptor) {
        open.remove(descriptor.digest)?.forEach {
            try {
                it.close()
            } catch (_: IOException) {
                // nothing left to release
            } catch (_: KircException) {
                // the failure was already reported by the read
            }
        }
    }

    override fun failure(descriptor: Descriptor, error: Throwable): Throwable =
        (error as? InterruptedException) ?: failures.remove(descriptor.digest) ?: error

    private inner class Recording(private val digest: Digest, input: InputStream) : FilterInputStream(input) {
        override fun read(): Int = record { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = record { super.read(b, off, len) }

        override fun skip(n: Long): Long = record { super.skip(n) }

        override fun markSupported(): Boolean = false

        private inline fun <T> record(block: () -> T): T = try {
            block()
        } catch (e: KircException) {
            failures.putIfAbsent(digest, e)
            throw e
        }
    }
}
