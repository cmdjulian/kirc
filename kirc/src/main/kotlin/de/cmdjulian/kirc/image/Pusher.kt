package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.Protocol
import de.cmdjulian.kirc.client.PushedBlob
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.client.UploadSession
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Pushes an [ImageGraph] to [target] like `docker push`: the blobs in parallel (each `HEAD` first, mounted from
 * [mountFrom] if given, else uploaded), then the manifests children first by digest and the root by the tag (or digest)
 * of [target], byte-exact. For a manifest with a `subject` the registry did not process (no `OCI-Subject` header, no
 * referrers API), the referrers tag of the distribution spec is maintained.
 */
internal class Pusher(
    private val client: RegistryClient,
    private val target: ImageReference,
    private val parallelism: Int,
    private val progress: ProgressListener,
    private val mountFrom: RepositoryRef?,
) {
    private val repository = target.repositoryRef

    /**
     * Pushes [graph], taking the blob contents from [blobs]. Blobs the provider converts (see
     * [BlobProvider.conversion]) are uploaded with the digest and size computed while streaming, and the
     * manifests referring to them are rebuilt with the new descriptors before they are pushed.
     */
    fun push(graph: ImageGraph, blobs: BlobProvider): TransferResult {
        val transferred = AtomicLong()
        val abandoned = ConcurrentLinkedQueue<UploadSession>()
        val converted = ConcurrentHashMap<Digest, Descriptor>()
        try {
            Transfers.run(
                parallelism,
                graph.blobs.map { descriptor ->
                    {
                        try {
                            val conversion = blobs.conversion(descriptor)
                            val pushed = pushBlob(descriptor, conversion, blobs, abandoned)
                            transferred.addAndGet(if (pushed.outcome == PushedBlob.Outcome.UPLOADED) pushed.size else 0)
                            if (conversion !=
                                null
                            ) {
                                converted[descriptor.digest] = Descriptor(conversion.mediaType, pushed.digest, pushed.size)
                            }
                        } catch (e: Throwable) {
                            throw blobs.failure(descriptor, e)
                        } finally {
                            blobs.release(descriptor)
                        }
                    }
                },
            )
        } catch (e: Throwable) {
            // sessions of cancelled uploads; an interrupted caller leaves them to expire
            if (e !is InterruptedException && !Thread.currentThread().isInterrupted) abandoned.forEach(::cancelQuietly)
            throw e
        }
        val pushed = if (converted.isEmpty()) graph else ManifestRewriter.rewrite(graph, converted)
        pushed.manifests.forEachIndexed { i, node ->
            val reference = if (i == pushed.manifests.lastIndex) target else repository.withDigest(node.descriptor.digest)
            putManifest(reference, node)
        }
        return TransferResult(target, pushed.root, pushed.manifests.map { it.descriptor }, pushed.blobs, transferred.get())
    }

    /**
     * Pushes one blob. A blob with a [conversion] differs from [descriptor] (e.g. a layer compressed on the fly): it
     * is streamed with unknown size and digest, which the result reports; its progress counts the bytes of
     * [descriptor] read for it.
     */
    private fun pushBlob(
        descriptor: Descriptor,
        conversion: Conversion?,
        blobs: BlobProvider,
        abandoned: ConcurrentLinkedQueue<UploadSession>,
    ): PushedBlob {
        val blobProgress = BlobProgress(progress, descriptor)
        val sourceFailure = AtomicReference<Throwable>()
        val tracked = if (conversion != null) {
            BlobSource.of { SourceFailures(conversion.open { blobProgress.track(it) }, sourceFailure) }
        } else {
            val source = blobs.open(descriptor)
            // keeps the source seekable: a chunked upload or a retry opens it at the offset it sends from
            BlobSource.ranged(
                { offset, length -> SourceFailures(blobProgress.track(source.open(offset, length), offset), sourceFailure) },
                descriptor.size,
                descriptor.digest,
            )
        }
        val pushed = try {
            try {
                client.pushBlob(repository, tracked, mountFrom, abandoned::add)
            } catch (e: KircException) {
                // a mount the credentials do not allow (no pull on the source) falls back to an upload, like docker
                if (mountFrom == null || (e !is DeniedException && e !is UnauthorizedException)) throw e
                client.pushBlob(repository, tracked, null, abandoned::add)
            }
        } catch (e: Exception) {
            // the transport reports a failing body read (e.g. a digest mismatch of the source) as a network error
            val cause = sourceFailure.get()
            if (cause == null || cause === e || e is InterruptedException) throw e
            throw cause.apply { addSuppressed(e) }
        }
        blobProgress.finished(
            when (pushed.outcome) {
                PushedBlob.Outcome.EXISTED -> ProgressEvent.Kind.EXISTED
                PushedBlob.Outcome.MOUNTED -> ProgressEvent.Kind.MOUNTED
                PushedBlob.Outcome.UPLOADED -> ProgressEvent.Kind.COMPLETED
            },
        )
        return if (pushed.size < 0) PushedBlob(pushed.digest, descriptor.size, pushed.outcome) else pushed
    }

    private fun putManifest(reference: ImageReference, node: ManifestNode) {
        val pushed = client.putManifest(reference, node.bytes, node.descriptor.mediaType)
        if (pushed.subject != null) return
        val manifest = Manifest.parse(node.bytes, node.descriptor.mediaType)
        val subject = manifest.subject ?: return
        updateReferrersTag(subject, node, manifest)
    }

    /**
     * Adds [node] to the referrers tag ([Protocol.referrersTag]) of [subject] (an image index listing the referrers), for
     * registries without referrers API. Concurrent updates by other clients can be lost, as the spec warns.
     */
    private fun updateReferrersTag(subject: Descriptor, node: ManifestNode, manifest: Manifest) {
        val tag = repository.withTag(Protocol.referrersTag(subject.digest))
        val existing = try {
            ImageIndex.parse(client.manifest(tag).bytes()).manifests
        } catch (_: NotFoundException) {
            emptyList()
        }
        if (existing.any { it.digest == node.descriptor.digest }) return
        val artifactType = manifest.artifactType ?: (manifest as? ImageManifest)?.config?.mediaType
        val entry = Descriptor(
            node.descriptor.mediaType,
            node.descriptor.digest,
            node.bytes.size.toLong(),
            annotations = manifest.annotations,
            artifactType = artifactType,
        )
        val index = ImageIndex(MediaTypes.OCI_INDEX, existing + entry).encode()
        client.putManifest(tag, index, MediaTypes.OCI_INDEX)
    }

    private fun cancelQuietly(session: UploadSession) {
        try {
            client.cancelUpload(session)
        } catch (_: KircException) {
            // best effort, the original failure matters
        }
    }
}

/** Records the first exception reading [input] throws (but an interrupt) in [failure]. */
private class SourceFailures(input: InputStream, private val failure: AtomicReference<Throwable>) : FilterInputStream(input) {
    override fun read(): Int = recorded { super.read() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = recorded { super.read(b, off, len) }

    override fun skip(n: Long): Long = recorded { super.skip(n) }

    override fun markSupported(): Boolean = false

    private inline fun <T> recorded(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        if (e !is InterruptedException && e !is InterruptedIOException) failure.compareAndSet(null, e)
        throw e
    }
}

/** The blob contents of a push. */
internal interface BlobProvider {
    /** The content of [descriptor]. */
    fun open(descriptor: Descriptor): BlobSource

    /** Called after the push of [descriptor] ended, also on failure, to release what [open] opened. */
    fun release(descriptor: Descriptor) {}

    /** The exception to throw when the push of [descriptor] failed with [error]. */
    fun failure(descriptor: Descriptor, error: Throwable): Throwable = error

    /**
     * How blob [descriptor] is converted while it is pushed (e.g. an uncompressed layer compressed on the fly, its
     * digest and size unknown until it was uploaded), `null` to push the content of [open] as it is.
     */
    fun conversion(descriptor: Descriptor): Conversion? = null
}

/**
 * A blob converted while it is pushed: [open] returns the converted content of the media type [mediaType], reading
 * the original content through the `track` function it is given (which reports the progress).
 */
internal class Conversion(val mediaType: String, val open: (track: (InputStream) -> InputStream) -> InputStream)
