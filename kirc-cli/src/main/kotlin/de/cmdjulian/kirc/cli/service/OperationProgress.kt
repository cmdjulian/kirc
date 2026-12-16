package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.MediaTypes

/**
 * Receives the progress of an operation as it happens instead of the operation printing it: its steps (`Resolving
 * alpine:3`, `Querying OSV for 52 packages`) and, for a step that moves layer bytes (a copy, a pull, a read of the
 * layers), each layer's progress. The CLI shows it on stderr (`TerminalProgress`), the MCP server sends transfers as
 * progress notifications. Implementations must be thread-safe: transfers report from several threads at once.
 */
internal interface OperationProgress {
    /** A new step started, e.g. `Resolving alpine:3`; the previous one is done. */
    fun step(text: String) = Unit

    /** [done] of [total] units of the current step are finished. */
    fun advance(done: Int, total: Int) = Unit

    /**
     * A new step that moves layer bytes started; the previous one is done. Its layers report through [onEvent] or
     * [layer]. A terminal shows it as [verb] with a bar per layer while it runs and as `Copying 6 layers · 12.2 MiB`
     * when done; a [subject] is added as `… of v1`, [finalizing] names what happens after the last layer (`writing
     * layout...`).
     */
    fun transfer(verb: String, subject: String? = null, finalizing: String? = null) = Unit

    /** A blob of the running transfer started, advanced, finished, existed or was mounted. */
    fun onEvent(event: ProgressEvent) = layer(LayerProgress.of(event))

    /** A layer of the running transfer that kirc reads itself (no library transfer) started, advanced or finished. */
    fun layer(update: LayerProgress) = Unit

    /** The running transfer finished; [action] names it (`pushed`, `synced v1`). */
    fun finish(action: String, result: TransferResult) = Unit

    /** Discards all progress. */
    object None : OperationProgress
}

/**
 * The progress of one blob of a transfer, like a [ProgressEvent] (which only the library creates): [key] names it
 * (the short digest), [bytes] of [total] are done, [totalBlobs] is the number of blobs of the transfer when known.
 * [isLayer] is false for a config blob, which a finished transfer does not count as a layer. [cached] is true for a
 * blob the library read from the blob cache instead of downloading it ([ProgressEvent.isCached]).
 */
internal data class LayerProgress(
    val kind: ProgressEvent.Kind,
    val key: String,
    val bytes: Long,
    val total: Long,
    val totalBlobs: Int? = null,
    val isLayer: Boolean = true,
    val cached: Boolean = false,
) {
    companion object {
        /** The length of a blob's [key]: the first hex digits of its digest, like Docker shows a layer. */
        const val KEY_LENGTH = 12

        /** [event] as a [LayerProgress]. */
        fun of(event: ProgressEvent): LayerProgress = LayerProgress(
            event.kind,
            event.descriptor.digest.hex.take(KEY_LENGTH),
            event.bytes,
            event.total,
            event.totalBlobs,
            isLayer = !isConfig(event.descriptor.mediaType),
            cached = event.isCached,
        )

        /** Whether [mediaType] is an image config, which a finished transfer does not count as a layer. */
        fun isConfig(mediaType: String?): Boolean =
            mediaType == MediaTypes.OCI_CONFIG || mediaType == MediaTypes.DOCKER_CONFIG || mediaType == MediaTypes.OCI_EMPTY
    }
}
