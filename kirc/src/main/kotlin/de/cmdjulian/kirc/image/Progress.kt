package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Descriptor
import java.io.FilterInputStream
import java.io.InputStream

/**
 * Receives the progress of the blob transfers of a pull, push, copy or export (see [TransferOption.progress] and
 * [ExportOption.progress]). Blobs are transferred in parallel, so it is called from several threads at once and must
 * be thread-safe and fast (it runs on the transfer's thread).
 */
public fun interface ProgressListener {
    /** Called for every [ProgressEvent]. Exceptions thrown here fail the transfer. */
    public fun onProgress(event: ProgressEvent)

    public companion object {
        /** Ignores all events. */
        @JvmField
        public val NONE: ProgressListener = ProgressListener { }
    }
}

/**
 * The progress of one blob. Every blob gets exactly one final event ([Kind.COMPLETED], [Kind.EXISTED] or
 * [Kind.MOUNTED]) unless the transfer fails; [Kind.STARTED] and [Kind.PROGRESS] only come when bytes are transferred.
 *
 * @property kind what happened
 * @property descriptor the blob. For a layer of an image archive that is compressed while it is pushed (see
 *   a [Compression] option of the push) it is the uncompressed layer as the archive has it, [bytes] counts how much of it was
 *   read (compressed and sent), and the [TransferResult] lists the compressed layer (another digest and size).
 * @property bytes the bytes transferred so far: the highest position reached (an upload sent again, e.g. after a
 *   401, is not reported until it gets beyond that), [total] for [Kind.COMPLETED], 0 for the other final kinds
 * @property total the size of the blob, `descriptor.size`
 */
public class ProgressEvent internal constructor(public val kind: Kind, public val descriptor: Descriptor, public val bytes: Long) {
    public val total: Long get() = descriptor.size

    /** What happened to a blob. */
    public enum class Kind {
        /** The first bytes are being transferred. */
        STARTED,

        /** More bytes were transferred; sent at most every [PROGRESS_STEP] bytes. */
        PROGRESS,

        /** The blob was transferred and verified. */
        COMPLETED,

        /** The target already had the blob, nothing was transferred. */
        EXISTED,

        /** The blob was mounted from another repository of the target registry, nothing was transferred. */
        MOUNTED,
    }

    override fun toString(): String = "ProgressEvent($kind, ${descriptor.digest}, $bytes/$total)"

    public companion object {
        /** [Kind.PROGRESS] events are sent at most once per this many bytes (512 KiB) and at the end. */
        public const val PROGRESS_STEP: Long = 512L * 1024
    }
}

/**
 * Reports the progress of one blob to [listener]. Streams opened again (retries, chunks starting at an offset) report
 * only beyond the highest position reached so far.
 */
internal class BlobProgress(private val listener: ProgressListener, private val descriptor: Descriptor) {
    @Volatile
    private var started = false

    @Volatile
    private var reported = 0L

    /**
     * Wraps [input], which starts at byte [offset] of the blob: its first read sends [ProgressEvent.Kind.STARTED],
     * then reads send [ProgressEvent.Kind.PROGRESS].
     */
    fun track(input: InputStream, offset: Long = 0): InputStream = Tracking(input, offset)

    fun finished(kind: ProgressEvent.Kind) =
        listener.onProgress(ProgressEvent(kind, descriptor, if (kind == ProgressEvent.Kind.COMPLETED) descriptor.size else 0))

    private fun advanced(position: Long) {
        if (!started) {
            started = true
            listener.onProgress(ProgressEvent(ProgressEvent.Kind.STARTED, descriptor, 0))
        }
        val last = reported
        if (position >= last + ProgressEvent.PROGRESS_STEP || (position >= descriptor.size && position > last)) {
            reported = position
            listener.onProgress(ProgressEvent(ProgressEvent.Kind.PROGRESS, descriptor, position))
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
