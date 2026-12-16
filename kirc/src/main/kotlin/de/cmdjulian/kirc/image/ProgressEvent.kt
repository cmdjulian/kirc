package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Descriptor

/**
 * The progress of one blob. Every blob gets [Kind.QUEUED] when planned (optional for custom/legacy callers), followed
 * by [Kind.STARTED] and [Kind.PROGRESS] when bytes are transferred, and exactly one final event ([Kind.COMPLETED],
 * [Kind.EXISTED] or [Kind.MOUNTED]) unless the transfer fails.
 *
 * @property kind what happened
 * @property descriptor the blob. For a layer of an image archive that is compressed while it is pushed (see
 *   a [Compression] option of the push) it is the uncompressed layer as the archive has it, [bytes] counts how much of it was
 *   read (compressed and sent), and the [TransferResult] lists the compressed layer (another digest and size).
 * @property bytes the bytes transferred so far: the highest position reached (an upload sent again, e.g. after a
 *   401, is not reported until it gets beyond that), [total] for [Kind.COMPLETED], 0 for the other final kinds
 * @property total the size of the blob, `descriptor.size`
 * @property totalBlobs total number of blobs in the transfer when known upfront, or `null`
 * @property isCached whether the blob is read from the [de.cmdjulian.kirc.client.BlobCache] of the reading client
 *   instead of downloaded; set on [Kind.STARTED], [Kind.PROGRESS] and [Kind.COMPLETED] of such a blob, `false` for
 *   every other event
 */
public class ProgressEvent internal constructor(
    public val kind: Kind,
    public val descriptor: Descriptor,
    public val bytes: Long,
    public val totalBlobs: Int? = null,
    public val isCached: Boolean = false,
) {
    public val total: Long get() = descriptor.size

    /** What happened to a blob. */
    public enum class Kind {
        /** The blob is queued for transfer. */
        QUEUED,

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

    override fun toString(): String = "ProgressEvent($kind, ${descriptor.digest}, $bytes/$total${if (isCached) ", cached" else ""})"

    public companion object {
        /** [Kind.PROGRESS] events are sent at most once per this many bytes (512 KiB) and at the end. */
        public const val PROGRESS_STEP: Long = 512L * 1024
    }
}
