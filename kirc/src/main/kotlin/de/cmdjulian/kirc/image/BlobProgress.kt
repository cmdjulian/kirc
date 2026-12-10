package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Descriptor
import java.io.FilterInputStream
import java.io.InputStream

/**
 * Reports the progress of one blob to [listener]. Streams opened again (retries, chunks starting at an offset) report
 * only beyond the highest position reached so far.
 */
internal class BlobProgress(
    private val listener: ProgressListener,
    private val descriptor: Descriptor,
    private val totalBlobs: Int? = null,
) {
    @Volatile
    private var started = false

    @Volatile
    private var reported = 0L

    /** Reports that this blob is queued for transfer. */
    fun queued() = listener.onProgress(ProgressEvent(ProgressEvent.Kind.QUEUED, descriptor, 0, totalBlobs))

    /**
     * Wraps [input], which starts at byte [offset] of the blob: its first read sends [ProgressEvent.Kind.STARTED],
     * then reads send [ProgressEvent.Kind.PROGRESS].
     */
    fun track(input: InputStream, offset: Long = 0): InputStream = Tracking(input, offset)

    fun finished(kind: ProgressEvent.Kind) =
        listener.onProgress(ProgressEvent(kind, descriptor, if (kind == ProgressEvent.Kind.COMPLETED) descriptor.size else 0, totalBlobs))

    private fun advanced(position: Long) {
        if (!started) {
            started = true
            listener.onProgress(ProgressEvent(ProgressEvent.Kind.STARTED, descriptor, 0, totalBlobs))
        }
        val last = reported
        if (position >= last + ProgressEvent.PROGRESS_STEP || (position >= descriptor.size && position > last)) {
            reported = position
            listener.onProgress(ProgressEvent(ProgressEvent.Kind.PROGRESS, descriptor, position, totalBlobs))
        }
    }

    private inner class Tracking(input: InputStream, private var position: Long) : FilterInputStream(input) {

        override fun read(): Int = super.read().also { if (it >= 0) advance(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) advance(it.toLong()) }

        override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) position += it }

        override fun markSupported(): Boolean = false

        private fun advance(read: Long) {
            position += read
            advanced(position)
        }
    }
}
