package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.terminal.Terminal
import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TransferResult
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Renders [ProgressEvent]s to [out] (stderr). On an interactive TTY (`console = true`, by default whether stderr is a
 * terminal, see [isStderrTerminal]), draws a throttled ANSI progress bar
 * per in-flight blob (at most [maxLiveLines] lines including a live footer with blob count, transferred bytes, and
 * phase spinner) and prints a finished blob once above them; when redirected (`console = false`), prints one line per
 * completed/existing/mounted blob.
 */
@Suppress("LongParameterList") // rendering settings with defaults, passed by name
internal class ProgressRenderer(
    private val quiet: Boolean,
    private val console: Boolean = isStderrTerminal(),
    private val out: PrintStream = System.err,
    private val maxLiveLines: Int = DEFAULT_MAX_LIVE_LINES,
    private val transferringLabel: String = "transferring...",
    private val finalizingLabel: String = "finalizing...",
    private val spinnerIntervalMs: Long = DEFAULT_SPINNER_INTERVAL_MS,
    private val terminalWidth: () -> Int = ::detectTerminalWidth,
) : OperationProgress,
    AutoCloseable {
    init {
        require(maxLiveLines >= 1) { "maxLiveLines must be at least 1" }
    }

    private data class BlobProgress(
        val digest: String,
        val total: Long,
        @Volatile var transferred: Long = 0L,
        @Volatile var queued: Boolean = false,
        @Volatile var status: String? = null,
    )

    /** Blobs of the current transfer in fixed insertion order; guarded by [lock]. */
    private val active = LinkedHashMap<String, BlobProgress>()
    private val lastDrawNanos = AtomicLong(0L)
    private val drawnLines = AtomicInteger(0)
    private val tickerRunning = AtomicBoolean(false)
    private val lock = Any()
    private var tickerThread: Thread? = null
    private var spinnerIndex = 0
    private var knownTotalBlobs: Int? = null
    private var cursorHidden = false
    private var shutdownHook: Thread? = null

    override fun onEvent(event: ProgressEvent) {
        onBlobEvent(event.kind, event.descriptor.digest.hex.take(12), event.bytes, event.total, event.totalBlobs)
    }

    /** Handles one blob event given by its parts; [onEvent] delegates here (separated so tests can drive it). */
    internal fun onBlobEvent(kind: ProgressEvent.Kind, key: String, bytes: Long, total: Long, totalBlobs: Int? = null) {
        if (quiet) return
        if (!console) {
            when (kind) {
                ProgressEvent.Kind.COMPLETED -> out.println("  $key: done (${formatBytes(total)}) ($total bytes)")
                ProgressEvent.Kind.EXISTED -> out.println("  $key: exists")
                ProgressEvent.Kind.MOUNTED -> out.println("  $key: mounted")
                else -> Unit
            }
            return
        }
        synchronized(lock) {
            if (totalBlobs != null) {
                knownTotalBlobs = totalBlobs
            }
            val state = active.getOrPut(key) { BlobProgress(key, total) }
            when (kind) {
                ProgressEvent.Kind.QUEUED -> if (state.status == null && state.transferred == 0L) state.queued = true

                ProgressEvent.Kind.STARTED -> {
                    state.queued = false
                    state.transferred = bytes
                }

                ProgressEvent.Kind.PROGRESS -> {
                    state.queued = false
                    state.transferred = bytes
                }

                ProgressEvent.Kind.COMPLETED -> {
                    state.queued = false
                    state.transferred = total
                    state.status = "Download complete"
                }

                ProgressEvent.Kind.EXISTED -> {
                    state.queued = false
                    state.status = "Already exists"
                }

                ProgressEvent.Kind.MOUNTED -> {
                    state.queued = false
                    state.status = "Mounted"
                }
            }
            ensureTickerLocked()
            val now = System.nanoTime()
            val terminalEvent = state.status != null
            val allQueued = kind == ProgressEvent.Kind.QUEUED &&
                knownTotalBlobs != null &&
                active.size >= (knownTotalBlobs ?: 0)
            if (terminalEvent || allQueued || now - lastDrawNanos.get() >= REDRAW_INTERVAL_NANOS) {
                lastDrawNanos.set(now)
                redraw(includeFooter = true)
            }
        }
    }

    /**
     * Draws the final state of the current transfer and prints its summary. Afterwards the renderer starts from a clean
     * slate, so one instance can render several transfers in a row (e.g. one per tag in `sync`): the next transfer
     * neither redraws over this summary nor shows blobs (or their final status) of earlier transfers.
     */
    override fun finish(action: String, result: TransferResult) {
        finish(formatSummary(result.manifests.size, result.blobs.size, result.transferredBytes, action))
    }

    /** Prints [text] like a summary line, unless quiet. */
    override fun message(text: String) {
        if (!quiet) out.println(text)
    }

    /** Like [finish] with a ready [summary] line (separated so tests can drive it). */
    internal fun finish(summary: String) {
        if (quiet) return
        if (console) {
            stopTicker()
            synchronized(lock) {
                redraw(includeFooter = false)
                restoreCursorLocked()
                out.println()
                active.clear()
                drawnLines.set(0)
                lastDrawNanos.set(0L)
                spinnerIndex = 0
                knownTotalBlobs = null
            }
        }
        out.println(summary)
    }

    /** Stops the spinner and restores the terminal cursor if hidden (e.g. when interrupted via Ctrl+C). */
    override fun close() {
        if (!console) return
        stopTicker()
        synchronized(lock) {
            restoreCursorLocked()
            removeShutdownHookLocked()
        }
    }

    private fun stopTicker() {
        val threadToJoin: Thread?
        synchronized(lock) {
            tickerRunning.set(false)
            threadToJoin = tickerThread
            tickerThread = null
        }
        threadToJoin?.interrupt()
        threadToJoin?.join(500)
    }

    private fun restoreCursorLocked() {
        if (cursorHidden) {
            out.print("\u001B[?25h")
            out.flush()
            cursorHidden = false
        }
    }

    private fun ensureShutdownHookLocked() {
        if (shutdownHook != null) return
        val hook = Thread({
            synchronized(lock) {
                tickerRunning.set(false)
                restoreCursorLocked()
            }
        }, "kirc-progress-cursor")
        val _ = runCatching { Runtime.getRuntime().addShutdownHook(hook) }
        shutdownHook = hook
    }

    private fun removeShutdownHookLocked() {
        val hook = shutdownHook ?: return
        shutdownHook = null
        val _ = runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }

    private fun ensureTickerLocked() {
        if (tickerThread != null || spinnerIntervalMs <= 0L) return
        tickerRunning.set(true)
        val thread = Thread({
            while (tickerRunning.get()) {
                try {
                    Thread.sleep(spinnerIntervalMs)
                } catch (_: InterruptedException) {
                    if (!tickerRunning.get()) break
                }
                synchronized(lock) {
                    if (tickerRunning.get()) tickLocked()
                }
            }
        }, "kirc-progress-spinner")
        thread.isDaemon = true
        tickerThread = thread
        thread.start()
    }

    /**
     * Advances the spinner and redraws the live area, as the spinner thread does every [spinnerIntervalMs] (tests
     * without a spinner thread, `spinnerIntervalMs = 0`, call it to draw a frame deterministically).
     */
    internal fun tick() {
        if (quiet || !console) return
        synchronized(lock) { tickLocked() }
    }

    private fun tickLocked() {
        if (active.isNotEmpty()) {
            spinnerIndex = (spinnerIndex + 1) % SPINNER_FRAMES.size
            redraw(includeFooter = true)
        }
    }

    /**
     * Moves the cursor back to the start of the live area and redraws all blobs in fixed in-place rows (capped at
     * [maxLiveLines] when an image has more layers than fit), plus an optional footer.
     */
    private fun redraw(includeFooter: Boolean) {
        val frame = StringBuilder()
        frame.append("\u001B[?2026h")
        if (includeFooter && !cursorHidden) {
            frame.append("\u001B[?25l")
            cursorHidden = true
            ensureShutdownHookLocked()
        }
        // a line wider than the terminal wraps into two rows, and the cursor-up below would then not reach the top
        // of the previous frame: clip every line to the width minus one column
        val maxColumns = terminalWidth().let { if (it > 1) it - 1 else Int.MAX_VALUE }
        val prev = drawnLines.get()
        if (prev > 0) {
            frame.append("\u001B[${prev}A\r")
        }
        val entries = active.values.toList()
        val footerLines = if (includeFooter && entries.isNotEmpty()) 2 else 0
        val liveBudget = (maxLiveLines - footerLines).coerceAtLeast(1)
        val shown = if (entries.size <= liveBudget) entries.size else (liveBudget - 1).coerceAtLeast(0)
        var lines = 0
        for (state in entries.take(shown)) {
            frame.append(clip(formatLine(state), maxColumns)).append("\u001B[K\n")
            lines++
        }
        if (shown < entries.size) {
            frame.append(clip("  ... ${entries.size - shown} more", maxColumns)).append("\u001B[K\n")
            lines++
        }
        if (footerLines > 0) {
            frame.append("\u001B[K\n")
            frame.append(clip(formatFooter(entries), maxColumns)).append("\u001B[K\n")
            lines += 2
        }
        if (lines < prev) {
            frame.append("\u001B[J")
        }
        frame.append("\u001B[?2026l")
        out.print(frame.toString())
        out.flush()
        drawnLines.set(lines)
    }

    private fun formatFooter(entries: List<BlobProgress>): String {
        val completed = entries.count { it.status != null }
        val transferred = entries.sumOf { it.transferred }
        val total = knownTotalBlobs
        val countText = if (total != null) "$completed/$total blobs" else "$completed blobs"
        val allDone = if (total != null) completed >= total else entries.isNotEmpty() && completed == entries.size
        val spinner = SPINNER_FRAMES[spinnerIndex]
        val phase = if (allDone) finalizingLabel else transferringLabel
        return "  $spinner $countText (${formatBytes(transferred)}) · $phase"
    }

    companion object {
        /** Default upper bound of the redrawn area: fits standard 24-row terminals. */
        internal const val DEFAULT_MAX_LIVE_LINES = 24
        private const val REDRAW_INTERVAL_NANOS = 100_000_000L
        private const val DEFAULT_SPINNER_INTERVAL_MS = 100L
        private const val BAR_WIDTH = 20
        private val SPINNER_FRAMES = charArrayOf('⠋', '⠙', '⠹', '⠸', '⠼', '⠴', '⠦', '⠧', '⠇', '⠏')

        internal fun formatSummary(manifests: Int, blobs: Int, transferredBytes: Long, action: String): String =
            "  $manifests manifests, $blobs blobs, ${formatBytes(transferredBytes)} ($transferredBytes bytes) $action"

        private val BYTE_UNITS = listOf("KiB", "MiB", "GiB")
        private const val ROUNDED_UNIT_OVERFLOW = "1024.0"
        private const val WIDTH_REFRESH_NANOS = 1_000_000_000L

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

        /** [line] cut to at most [maxColumns] code points (every character the renderer prints is one column wide). */
        private fun clip(line: String, maxColumns: Int): String =
            if (line.codePointCount(0, line.length) <= maxColumns) line else line.substring(0, line.offsetByCodePoints(0, maxColumns))

        private val sizeTerminal: Terminal? by lazy { runCatching { Terminal() }.getOrNull() }

        /**
         * The width of the terminal stderr (where progress goes) is attached to. Mordant measures the terminal of stdin,
         * so its answer is only used when stdin is that same terminal; with stdin redirected (`kirc copy - reg/x <
         * image.tar`) the width is asked from stderr's terminal, see [stderrTerminalWidth]. Falls back to Mordant's
         * detection (the terminal size, else `COLUMNS`, else 79 columns).
         */
        private fun detectTerminalWidth(): Int {
            if (!stdinIsStderrTerminal()) stderrTerminalWidth()?.let { return it }
            return runCatching { sizeTerminal?.updateSize()?.width ?: 0 }.getOrDefault(0)
        }

        /** Whether stdin and stderr are the same terminal device; `false` where `/proc/self/fd` cannot tell. */
        private fun stdinIsStderrTerminal(): Boolean {
            fun target(fd: Int) = runCatching { Files.readSymbolicLink(Path.of("/proc/self/fd/$fd")).toString() }.getOrNull()
            val stdin = target(0) ?: return false
            return stdin == target(2)
        }

        @Volatile
        private var stderrWidth: Int? = null

        @Volatile
        private var stderrWidthCheckedNanos = 0L

        /**
         * The width of stderr's terminal from `stty size` run with stdin on stderr, asked at most every
         * [WIDTH_REFRESH_NANOS] (a resized window is picked up after that); `null` when unknown (Windows, no `stty`).
         */
        private fun stderrTerminalWidth(): Int? {
            val now = System.nanoTime()
            if (stderrWidthCheckedNanos != 0L && now - stderrWidthCheckedNanos < WIDTH_REFRESH_NANOS) return stderrWidth
            val width = if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) null else queryStderrWidth()
            stderrWidth = width
            stderrWidthCheckedNanos = now
            return width
        }

        private fun queryStderrWidth(): Int? = try {
            val process = ProcessBuilder("sh", "-c", "stty size <&2 2>/dev/null")
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
            if (process.waitFor(STDERR_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                // "<rows> <columns>"
                process.inputStream.readAllBytes().decodeToString().trim().split(' ').getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
            } else {
                process.destroyForcibly()
                null
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: IOException) {
            null
        }

        private fun formatLine(state: BlobProgress): String {
            val status = state.status
            if (status != null) {
                return "  ${state.digest}: $status"
            }
            if (state.queued) {
                return "  ${state.digest}: Waiting"
            }
            val total = state.total
            if (total <= 0L) {
                return "  ${state.digest}: Downloading ${formatBytes(state.transferred)}"
            }
            val ratio = (state.transferred.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
            val filled = (ratio * BAR_WIDTH).toInt()
            val bar = "=".repeat(filled) + if (filled < BAR_WIDTH) ">" + " ".repeat(BAR_WIDTH - filled - 1) else ""
            val pct = (ratio * 100).toInt()
            return "  ${state.digest}: Downloading [$bar] %3d%% %s / %s".format(
                Locale.ROOT,
                pct,
                formatBytes(state.transferred),
                formatBytes(total),
            )
        }
    }
}

/**
 * Whether this process's stderr, where progress is written, is a terminal. [System.console] does not tell: it looks at
 * stdin and stdout, so `kirc copy ... 2> copy.log` from an interactive shell would get live ANSI frames in the log.
 *
 * On Linux this reads where `/proc/self/fd/2` points to (a `/dev/pts/N` or `/dev/ttyN` device), elsewhere on Unix it
 * asks `sh -c '[ -t 2 ]'` with stderr inherited; on Windows (neither available) it falls back to [System.console].
 */
internal fun isStderrTerminal(): Boolean {
    val fd = Path.of("/proc/self/fd/2")
    if (Files.exists(fd, LinkOption.NOFOLLOW_LINKS)) {
        val target = runCatching { Files.readSymbolicLink(fd).toString() }.getOrNull() ?: return false
        return target.startsWith("/dev/pts/") || target.startsWith("/dev/tty") || target == "/dev/console"
    }
    if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) return System.console() != null
    return runCatching {
        val process = ProcessBuilder("sh", "-c", "[ -t 2 ]")
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        val exited = process.waitFor(STDERR_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!exited) process.destroyForcibly()
        exited && process.exitValue() == 0
    }.getOrDefault(false)
}

private const val STDERR_PROBE_TIMEOUT_SECONDS = 5L
