package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RequestBody
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * The strategy of [RegistryClient.pushBlob], like `docker push`, on top of the upload endpoints of [client]: skip a
 * blob the repository has, mount it, upload a small one in one request, upload in chunks of [chunkSize] if set, else
 * stream it.
 */
internal class BlobPusher(private val client: RegistryClient, private val chunkSize: Long?) {
    /** See [RegistryClient.pushBlob]; an upload session that could not be cancelled is handed to [abandoned]. */
    fun push(repository: RepositoryRef, source: BlobSource, mountFrom: RepositoryRef?, abandoned: ((UploadSession) -> Unit)?): PushedBlob {
        val known = source.digest
        var session: UploadSession? = null
        if (known != null) {
            client.headBlob(repository, known)?.let { return PushedBlob(known, source.size ?: it.size, PushedBlob.Outcome.EXISTED) }
            if (mountFrom != null && mountFrom != repository && mountFrom.registry == repository.registry) {
                val mount = client.mountBlob(repository, known, mountFrom)
                if (mount.isMounted) return PushedBlob(known, source.size ?: -1, PushedBlob.Outcome.MOUNTED)
                session = mount.session
            }
        }
        var interrupted = false
        // the session to cancel if the upload fails: each response may move the upload to a new Location
        var latest: UploadSession? = session
        try {
            val started = session ?: client.startUpload(repository)
            latest = started
            val pushed = upload(started, source) { latest = it }
            latest = null
            return pushed
        } catch (e: InterruptedException) {
            interrupted = true
            throw e
        } finally {
            latest?.let { release(it, abandoned, interrupted || Thread.currentThread().isInterrupted) }
        }
    }

    /**
     * Uploads [source] to [session] in the way that fits what is known about it, passing every newer session a
     * response hands out to [moved].
     */
    private fun upload(session: UploadSession, source: BlobSource, moved: (UploadSession) -> Unit): PushedBlob {
        val known = source.digest
        val size = source.size
        return when {
            known != null && size != null && size <= MONOLITHIC_MAX ->
                PushedBlob(
                    client.completeUpload(session, known, bounded(source.body(0, size), size, known)),
                    size,
                    PushedBlob.Outcome.UPLOADED,
                )

            chunkSize != null && size != null -> uploadChunked(session, source, size, chunkSize, moved)

            else -> uploadStreamed(session, source, moved)
        }
    }

    /**
     * Cancels the failed upload [session]. An interrupted thread cannot send the `DELETE`: the registry expires the
     * session unless [abandoned] cancels it.
     */
    private fun release(session: UploadSession, abandoned: ((UploadSession) -> Unit)?, interrupted: Boolean) {
        if (interrupted) {
            abandoned?.invoke(session)
            return
        }
        try {
            client.cancelUpload(session)
        } catch (_: KircException) {
            // best effort, the original failure matters
        }
    }

    private fun uploadChunked(
        start: UploadSession,
        source: BlobSource,
        size: Long,
        chunkSize: Long,
        moved: (UploadSession) -> Unit,
    ): PushedBlob {
        val digest = source.digest ?: source.open(0).use { Digest.compute(it) }
        var session = start
        var stalled = 0
        while (session.offset < size) {
            val offset = session.offset
            val length = minOf(chunkSize, size - offset)
            val next = client.uploadChunk(session, bounded(source.body(offset, length), length, digest)).also(moved)
            if (next.offset > size) {
                throw UnexpectedStatusException(
                    "upload of $digest to ${session.repository}: registry confirmed ${next.offset} of $size bytes",
                    416,
                )
            }
            if (next.offset <= offset && ++stalled > MAX_STALLED_CHUNKS) {
                throw UnexpectedStatusException("upload of $digest to ${session.repository} makes no progress at offset $offset", 416)
            }
            if (next.offset > offset) stalled = 0
            session = next
        }
        return PushedBlob(client.completeUpload(session, digest), size, PushedBlob.Outcome.UPLOADED)
    }

    private fun uploadStreamed(session: UploadSession, source: BlobSource, moved: (UploadSession) -> Unit): PushedBlob {
        val known = source.digest
        val latest = AtomicReference<DigestingInputStream>()
        val body = RequestBody.Stream(source.size, {
            DigestingInputStream(source.open(0), known?.algorithm ?: Digest.Algorithm.SHA256).also(latest::set)
        }, BlobSource.OCTET_STREAM)
        val uploaded = try {
            client.uploadStream(session, body).also(moved)
        } catch (e: KircException) {
            // the transport refuses a body that is shorter or longer than its declared length
            val sent = latest.get()
            val size = source.size
            if (!isTruncatedOrOversizedUpload(sent, size)) throw e
            throw sizeMismatch(sent!!, size!!, known).apply { addSuppressed(e) }
        }
        val digesting = latest.get() ?: error("the transport did not read the blob")
        if (source.size != null && digesting.bytesRead != source.size) throw sizeMismatch(digesting, source.size, known)
        val actual = digesting.currentDigest()
        if (known != null && actual != known) throw DigestMismatchException(known, actual)
        return PushedBlob(client.completeUpload(uploaded, actual), digesting.bytesRead, PushedBlob.Outcome.UPLOADED)
    }

    private fun isTruncatedOrOversizedUpload(sent: DigestingInputStream?, size: Long?): Boolean {
        if (sent == null || size == null) return false
        return sent.bytesRead > size || (sent.isComplete && sent.bytesRead < size)
    }

    private fun sizeMismatch(sent: DigestingInputStream, size: Long, known: Digest?): DigestMismatchException {
        val read = if (sent.bytesRead > size) "more" else sent.bytesRead.toString()
        return DigestMismatchException(known ?: sent.currentDigest(), null, "size mismatch: expected $size bytes, got $read")
    }

    private fun bounded(body: RequestBody, expectedLength: Long, digest: Digest): RequestBody = when (body) {
        is RequestBody.Stream -> RequestBody.Stream(
            body.length,
            { ExactLengthInputStream(body.opener.open(), expectedLength, digest) },
            body.contentType,
        )

        else -> body
    }

    private class ExactLengthInputStream(input: InputStream, private val expected: Long, private val digest: Digest) :
        FilterInputStream(input) {
        private var read = 0L

        override fun read(): Int {
            val b = super.read()
            if (b < 0) {
                if (read != expected) throw DigestMismatchException(digest, null, "size mismatch: expected $expected bytes, got $read")
                return -1
            }
            if (++read > expected) throw DigestMismatchException(digest, null, "size mismatch: expected $expected bytes, got more")
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n < 0) {
                if (read != expected) throw DigestMismatchException(digest, null, "size mismatch: expected $expected bytes, got $read")
                return -1
            }
            read += n
            if (read > expected) throw DigestMismatchException(digest, null, "size mismatch: expected $expected bytes, got more")
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) {
                read += skipped
                if (read > expected) throw DigestMismatchException(digest, null, "size mismatch: expected $expected bytes, got more")
            }
            return skipped
        }

        override fun markSupported(): Boolean = false
    }

    private companion object {
        const val MONOLITHIC_MAX = 1024L * 1024
        const val MAX_STALLED_CHUNKS = 3
    }
}
