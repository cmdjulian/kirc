package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.ProgressRenderer
import de.cmdjulian.kirc.cli.service.LayerProgress
import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TransferResult
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ProgressToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Sends the progress of an operation as `notifications/progress` for [token]. The operation reports from the
 * library's transfer threads, so events go through an unbounded channel that one coroutine drains in order: the
 * operation never waits for the client. Only the end of each blob (done, existed, mounted) and of each transfer is
 * sent, so a large layer does not flood the client; `progress` counts them and only ever increases.
 */
internal class McpProgress(private val token: ProgressToken) : OperationProgress {
    private val queue = Channel<ProgressNotificationParams>(Channel.UNLIMITED)
    private var finished = 0L
    private var totalBlobs: Int? = null
    private var transfers = 0
    private val lock = Any()

    override fun layer(update: LayerProgress) {
        val status = when (update.kind) {
            ProgressEvent.Kind.COMPLETED -> "${if (update.cached) "cached" else "done"} (${ProgressRenderer.formatBytes(update.total)})"
            ProgressEvent.Kind.EXISTED -> "exists"
            ProgressEvent.Kind.MOUNTED -> "mounted"
            else -> return
        }
        // enqueued under the lock: transfer threads report at once, and progress must reach the client in order
        synchronized(lock) {
            if (transfers == 0 && update.totalBlobs != null) totalBlobs = update.totalBlobs
            finished++
            val params = ProgressNotificationParams(
                token,
                finished.toDouble(),
                totalBlobs?.toDouble()?.takeIf { it >= finished },
                "${update.key}: $status",
            )
            queue.trySend(params)
        }
    }

    override fun finish(action: String, result: TransferResult) {
        message(ProgressRenderer.formatSummary(result.manifests.size, result.blobs.size, result.transferredBytes, action))
    }

    /** Sends [text] as the end of a transfer. */
    fun message(text: String) {
        synchronized(lock) {
            transfers++
            // a second transfer (sync) has its own blob count, so no total is reported after the first one
            totalBlobs = null
            queue.trySend(ProgressNotificationParams(token, (++finished).toDouble(), null, text))
        }
    }

    /**
     * Runs [block] while this progress is sent through [send]; the notifications still queued when [block] returns are
     * sent before this returns, so they precede the tool result.
     */
    suspend fun <T> sending(send: suspend (ProgressNotification) -> Unit, block: suspend CoroutineScope.() -> T): T = coroutineScope {
        val sender = launch {
            for (params in queue) send(ProgressNotification(params))
        }
        try {
            block()
        } finally {
            queue.close()
            sender.join()
        }
    }
}
