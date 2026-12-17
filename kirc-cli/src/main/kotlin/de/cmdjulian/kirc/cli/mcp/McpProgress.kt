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
 * operation never waits for the client. Each step (`Resolving alpine:3`, `Querying OSV for 52 packages`), the end of
 * each blob (done, existed, mounted) and of each transfer is sent, and a step's advance (`3/176`) at most every
 * [advanceInterval] milliseconds and when it completes, so a large layer or a long scan does not flood the client but
 * keeps a client with a request timeout informed; `progress` counts the notifications and only ever increases.
 */
internal class McpProgress(
    private val token: ProgressToken,
    private val advanceInterval: Long = ADVANCE_INTERVAL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) : OperationProgress {
    private val queue = Channel<ProgressNotificationParams>(Channel.UNLIMITED)
    private var finished = 0L
    private var totalBlobs: Int? = null
    private var blobsDone = 0
    private val lock = Any()
    private var currentStep: String? = null
    private var lastAdvance = 0L

    override fun step(text: String) {
        synchronized(lock) {
            currentStep = text
            lastAdvance = 0L
            queue.trySend(ProgressNotificationParams(token, (++finished).toDouble(), null, text))
        }
    }

    override fun advance(done: Int, total: Int) {
        synchronized(lock) {
            val now = clock()
            if (done < total && now - lastAdvance < advanceInterval) return
            lastAdvance = now
            val text = currentStep?.let { "$it ($done/$total)" } ?: "$done/$total"
            queue.trySend(ProgressNotificationParams(token, (++finished).toDouble(), null, text))
        }
    }

    override fun transfer(verb: String, subject: String?, finalizing: String?) {
        // a terminal adds the layer count to the verb (`Detecting packages in 3 layers`); here the layers follow one by one
        step(listOfNotNull("$verb the layers", subject?.let { "of $it" }).joinToString(" "))
    }

    override fun layer(update: LayerProgress) {
        val status = when (update.kind) {
            ProgressEvent.Kind.COMPLETED -> "${if (update.cached) "cached" else "done"} (${ProgressRenderer.formatBytes(update.total)})"
            ProgressEvent.Kind.EXISTED -> "exists"
            ProgressEvent.Kind.MOUNTED -> "mounted"
            else -> return
        }
        // enqueued under the lock: transfer threads report at once, and progress must reach the client in order
        synchronized(lock) {
            if (blobsDone == 0 && update.totalBlobs != null) totalBlobs = update.totalBlobs
            blobsDone++
            // the blob count goes into the message: `progress` also counts the steps, so it cannot be a share of it
            val of = totalBlobs?.takeIf { it >= blobsDone }?.let { " ($blobsDone/$it)" }.orEmpty()
            queue.trySend(ProgressNotificationParams(token, (++finished).toDouble(), null, "${update.key}: $status$of"))
        }
    }

    override fun finish(action: String, result: TransferResult) {
        message(ProgressRenderer.formatSummary(result.manifests.size, result.blobs.size, result.transferredBytes, action))
    }

    /** Sends [text] as the end of a transfer. */
    fun message(text: String) {
        synchronized(lock) {
            // a second transfer (sync) has its own blobs
            blobsDone = 0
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

/** How often a step's advance is sent at most, in milliseconds. */
private const val ADVANCE_INTERVAL_MILLIS = 1_000L
