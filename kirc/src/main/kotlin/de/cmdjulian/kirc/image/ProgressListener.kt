package de.cmdjulian.kirc.image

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
