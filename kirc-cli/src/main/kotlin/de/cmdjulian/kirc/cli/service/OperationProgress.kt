package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TransferResult

/**
 * Receives the progress of a long operation (a copy, sync, pull for `dive`) instead of the operation printing it. The
 * CLI renders it on stderr (`ProgressRenderer`), the MCP server sends it as progress notifications.
 */
internal interface OperationProgress {
    /** A blob of the running transfer started, advanced, finished, existed or was mounted. */
    fun onEvent(event: ProgressEvent)

    /** A transfer finished; [action] names it (`pushed`, `synced v1`). */
    fun finish(action: String, result: TransferResult)

    /** A step without blob events finished, e.g. an archive sent to the daemon as it is. */
    fun message(text: String)

    /** Discards all progress. */
    object None : OperationProgress {
        override fun onEvent(event: ProgressEvent) = Unit

        override fun finish(action: String, result: TransferResult) = Unit

        override fun message(text: String) = Unit
    }
}
