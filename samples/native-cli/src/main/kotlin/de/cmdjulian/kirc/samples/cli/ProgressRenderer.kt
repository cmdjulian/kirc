package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TransferResult
import java.io.PrintStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Renders [ProgressEvent]s to [out]. On an interactive TTY (`console = true`), draws a throttled ANSI progress bar
 * per in-flight blob (at most [maxLiveLines] lines, the rest summed up in one line) and prints a finished blob once
 * above them; when redirected (`console = false`), prints one line per completed/existing/mounted blob.
 */
internal class ProgressRenderer(
    private val quiet: Boolean,
    private val console: Boolean = System.console() != null,
    private val out: PrintStream = System.err,
    private val maxLiveLines: Int = DEFAULT_MAX_LIVE_LINES,
) {
    init {
        require(maxLiveLines >= 1) { "maxLiveLines must be at least 1" }
    }

    private data class BlobProgress(
        val digest: String,
        val total: Long,
        @Volatile var transferred: Long = 0L,
        @Volatile var status: String? = null,
    )

    /** Blobs not printed as finished yet, in the order they were first seen; guarded by [lock]. */
    private val active = LinkedHashMap<String, BlobProgress>()
    private val lastDrawNanos = AtomicLong(0L)
    private val drawnLines = AtomicInteger(0)
    private val lock = Any()

    fun onEvent(event: ProgressEvent) {
        onBlobEvent(event.kind, event.descriptor.digest.hex.take(12), event.bytes, event.total)
    }

    /** Handles one blob event given by its parts; [onEvent] delegates here (separated so tests can drive it). */
    internal fun onBlobEvent(kind: ProgressEvent.Kind, key: String, bytes: Long, total: Long) {
        if (quiet) return
        if (!console) {
            when (kind) {
                ProgressEvent.Kind.COMPLETED -> out.println("  $key: done ($total bytes)")
                ProgressEvent.Kind.EXISTED -> out.println("  $key: exists")
                ProgressEvent.Kind.MOUNTED -> out.println("  $key: mounted")
                else -> Unit
            }
            return
        }
        synchronized(lock) {
            val state = active.getOrPut(key) { BlobProgress(key, total) }
            when (kind) {
                ProgressEvent.Kind.STARTED -> state.transferred = bytes

                ProgressEvent.Kind.PROGRESS -> state.transferred = bytes

                ProgressEvent.Kind.COMPLETED -> {
                    state.transferred = total
                    state.status = "done"
                }

                ProgressEvent.Kind.EXISTED -> state.status = "exists"

                ProgressEvent.Kind.MOUNTED -> state.status = "mounted"
            }
            val now = System.nanoTime()
            val terminalEvent = state.status != null
            if (terminalEvent || now - lastDrawNanos.get() >= REDRAW_INTERVAL_NANOS) {
                lastDrawNanos.set(now)
                redraw()
            }
        }
    }

    /**
     * Draws the final state of the current transfer and prints its summary. Afterwards the renderer starts from a clean
     * slate, so one instance can render several transfers in a row (e.g. one per tag in `sync`): the next transfer
     * neither redraws over this summary nor shows blobs (or their final status) of earlier transfers.
     */
    fun finish(action: String, result: TransferResult) {
        finish(formatSummary(result.manifests.size, result.blobs.size, result.transferredBytes, action))
    }

    /** Like [finish] with a ready [summary] line (separated so tests can drive it). */
    internal fun finish(summary: String) {
        if (quiet) return
        if (console) {
            synchronized(lock) {
                redraw()
                out.println()
                active.clear()
                drawnLines.set(0)
                lastDrawNanos.set(0L)
            }
        }
        out.println(summary)
    }

    /**
     * Moves the cursor back to the start of the live area and clears it, prints the blobs that finished since the
     * last redraw once (they scroll away like normal output), then redraws the in-flight blobs. The live area never
     * has more than [maxLiveLines] lines, so the cursor can always get back to its first line.
     */
    private fun redraw() {
        val prev = drawnLines.get()
        if (prev > 0) {
            out.print("\u001B[${prev}A")
        }
        out.print("\r\u001B[J")
        val finished = active.values.filter { it.status != null }
        for (state in finished) {
            out.println(formatLine(state))
            active.remove(state.digest)
        }
        val inFlight = active.values
        val shown = if (inFlight.size <= maxLiveLines) inFlight.size else maxLiveLines - 1
        var lines = 0
        for (state in inFlight.take(shown)) {
            out.println(formatLine(state))
            lines++
        }
        if (shown < inFlight.size) {
            out.println("  ... ${inFlight.size - shown} more in progress")
            lines++
        }
        out.flush()
        drawnLines.set(lines)
    }

    companion object {
        /** Default upper bound of the redrawn area: fits even small terminals. */
        internal const val DEFAULT_MAX_LIVE_LINES = 10
        private const val REDRAW_INTERVAL_NANOS = 100_000_000L
        private const val BAR_WIDTH = 20

        internal fun formatSummary(manifests: Int, blobs: Int, transferredBytes: Long, action: String): String =
            "  $manifests manifests, $blobs blobs, ${formatBytes(transferredBytes)} ($transferredBytes bytes) $action"

        private val BYTE_UNITS = listOf("KiB", "MiB", "GiB")
        private const val ROUNDED_UNIT_OVERFLOW = "1024.0"

        /**
         * Formats [bytes] with one decimal in the largest binary unit (up to GiB) that keeps the value below 1024.
         *
         * The unit is chosen after rounding, so values just below a unit boundary (e.g. 1048575 bytes) render as
         * `1.0 MiB` rather than `1024.0 KiB`.
         */
        internal fun formatBytes(bytes: Long): String {
            if (bytes < 1L shl 10) return "$bytes B"
            for ((index, unit) in BYTE_UNITS.withIndex()) {
                val value = bytes / (1L shl (10 * (index + 1))).toDouble()
                val text = "%.1f".format(Locale.ROOT, value)
                val isLastUnit = index == BYTE_UNITS.lastIndex
                if (isLastUnit || (value < 1024.0 && text != ROUNDED_UNIT_OVERFLOW)) return "$text $unit"
            }
            error("unreachable")
        }

        private fun formatLine(state: BlobProgress): String {
            val status = state.status
            if (status != null) {
                val sizeText = if (state.total > 0) " (${formatBytes(state.total)})" else ""
                return "  ${state.digest}: $status$sizeText"
            }
            val total = state.total
            if (total <= 0L) {
                return "  ${state.digest}: ${formatBytes(state.transferred)}"
            }
            val ratio = (state.transferred.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
            val filled = (ratio * BAR_WIDTH).toInt()
            val bar = "=".repeat(filled) + if (filled < BAR_WIDTH) ">" + " ".repeat(BAR_WIDTH - filled - 1) else ""
            val pct = (ratio * 100).toInt()
            return "  ${state.digest} [$bar] %3d%% %s / %s".format(
                Locale.ROOT,
                pct,
                formatBytes(state.transferred),
                formatBytes(total),
            )
        }
    }
}
