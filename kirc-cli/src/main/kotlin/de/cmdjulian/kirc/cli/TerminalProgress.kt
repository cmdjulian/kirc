package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import de.cmdjulian.kirc.cli.service.LayerProgress
import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.image.TransferResult
import java.io.PrintStream
import java.util.Locale

private val SPINNER_FRAMES = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")
private const val FRAME_MILLIS = 80L
private const val MILLIS_PER_SECOND = 1000.0
private const val REDRAW_INTERVAL_NANOS = 100_000_000L

/** Upper bound of the redrawn area (the step line and its layer rows): fits standard 24-row terminals. */
internal const val DEFAULT_MAX_LIVE_LINES = 24

private const val ESC = "\u001B["
private const val HIDE_CURSOR = "$ESC?25l"
private const val SHOW_CURSOR = "$ESC?25h"
private const val SYNC_START = "$ESC?2026h"
private const val SYNC_END = "$ESC?2026l"
private const val CLEAR_TO_END_OF_LINE = "${ESC}K"
private const val CLEAR_TO_END_OF_SCREEN = "${ESC}J"

/**
 * The one live view of a command on stderr: its steps as a checklist, finished steps as `✔ Resolving app:1 (1.2s)`
 * lines, the running one with a spinner, its counter and the time so far. A [transfer] step shows a Docker-like bar
 * per layer (see [ProgressRenderer]) nested under its line while it runs and collapses to one line when done, e.g.
 * `✔ Copying 6 layers · 12.2 MiB (2.1s)`, or `✔ Reading 6 layers · 12.2 MiB (4 cached, 0.3s)` when layers came from
 * the blob cache.
 *
 * [enabled] false (stderr no terminal, `--quiet`, `--json`, a machine format) shows nothing at all. [close] finishes
 * the last step and, with [blankLineAfter] and steps shown, leaves one blank line before the report that follows; call
 * [fail] first when the operation failed, or use [track]. [frameMillis] 0 starts no spinner thread (tests call [tick]).
 */
@Suppress("LongParameterList", "TooManyFunctions") // rendering settings with defaults, passed by name
internal class TerminalProgress(
    private val enabled: Boolean = isStderrTerminal(),
    private val out: PrintStream = System.err,
    private val clock: () -> Long = System::currentTimeMillis,
    private val frameMillis: Long = FRAME_MILLIS,
    private val terminalWidth: () -> Int = ProgressRenderer::detectTerminalWidth,
    private val maxLiveLines: Int = DEFAULT_MAX_LIVE_LINES,
    private val blankLineAfter: Boolean = true,
) : OperationProgress,
    AutoCloseable {
    init {
        require(maxLiveLines >= 2) { "maxLiveLines must be at least 2" }
    }

    /** A running transfer step: its layers and how its finished line reads. */
    private class Transfer(val verb: String, val subject: String?, val finalizing: String?) {
        val bars = ProgressRenderer()
        var result: TransferResult? = null

        /** `Copying 6 layers of v1` with the layers known so far, `Copying layers of v1` before the first one. */
        val runningText: String get() = layersText(bars.knownLayers().takeIf { it > 0 })

        private val of: String get() = subject?.let { " of $it" }.orEmpty()

        private fun layersText(count: Int?): String = when (count) {
            null -> "$verb layers$of"
            1 -> "$verb 1 layer$of"
            else -> "$verb $count layers$of"
        }

        fun doneText(): String {
            var layers = bars.layerCount()
            var bytes = bars.layerBytes()
            val result = result
            if (layers == 0 && result != null) {
                val blobs = result.blobs.filterNot { LayerProgress.isConfig(it.mediaType) }
                layers = blobs.size
                bytes = blobs.sumOf { it.size }
            }
            if (layers == 0) return verb + subject?.let { " $it" }.orEmpty()
            return "${layersText(layers)} · ${ProgressRenderer.formatBytes(bytes)}"
        }
    }

    private class Step(val text: String, val startedAt: Long, val transfer: Transfer?) {
        var counter: String = ""
    }

    private val lock = Any()
    private var current: Step? = null
    private var frame = 0
    private var drawnLines = 0
    private var lastDrawNanos = 0L
    private var shownSteps = 0
    private var failed = false
    private var closed = false
    private var cursorHidden = false
    private var shutdownHook: Thread? = null
    private var ticker: Thread? = null

    override fun step(text: String) = start(clean(text), null)

    override fun transfer(verb: String, subject: String?, finalizing: String?) =
        start(clean(verb), Transfer(clean(verb), subject?.let(::clean), finalizing?.let(::clean)))

    override fun advance(done: Int, total: Int) {
        if (!enabled) return
        synchronized(lock) {
            val step = current ?: return
            step.counter = "$done/$total"
            draw()
        }
    }

    override fun layer(update: LayerProgress) {
        if (!enabled) return
        synchronized(lock) {
            if (closed) return
            // blobs without a transfer step (a service that did not announce one) still get their bars
            val transfer = current?.transfer ?: Transfer("Transferring", null, null).also { startLocked(it.verb, it) }
            val urgent = transfer.bars.update(update)
            val now = System.nanoTime()
            if (urgent || now - lastDrawNanos >= REDRAW_INTERVAL_NANOS) draw()
        }
        ensureTicker()
    }

    override fun finish(action: String, result: TransferResult) {
        if (!enabled) return
        synchronized(lock) {
            current?.transfer?.result = result
            finishCurrent(green("✔"))
        }
    }

    /** Marks the running step as failed; [close] then leaves it as `✘ step`. */
    fun fail() {
        if (!enabled) return
        synchronized(lock) {
            if (closed) return
            finishCurrent(red("✘"), failed = true)
            failed = true
            closed = true
        }
        stopTicker()
    }

    override fun close() {
        if (!enabled) return
        synchronized(lock) {
            if (!closed) finishCurrent(green("✔"))
            closed = true
            restoreCursor()
            val hook = shutdownHook
            if (hook != null) {
                val _ = runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
                shutdownHook = null
            }
            if (blankLineAfter && shownSteps > 0 && !failed) {
                out.print("\n")
                out.flush()
                shownSteps = 0
            }
        }
        stopTicker()
    }

    /** Runs [block], marking the running step failed if it throws, and closes. */
    inline fun <T> track(block: (TerminalProgress) -> T): T {
        try {
            return block(this)
        } catch (e: Throwable) {
            fail()
            throw e
        } finally {
            close()
        }
    }

    /** Advances the spinner and redraws, as the spinner thread does every [frameMillis]. */
    internal fun tick() {
        if (!enabled) return
        synchronized(lock) { if (!closed && current != null) draw() }
    }

    private fun start(text: String, transfer: Transfer?) {
        if (!enabled) return
        synchronized(lock) {
            if (closed) return
            startLocked(text, transfer)
        }
        ensureTicker()
    }

    private fun startLocked(text: String, transfer: Transfer?) {
        finishCurrent(green("✔"))
        current = Step(text, clock(), transfer)
        draw()
    }

    /**
     * Replaces the live area with the finished line of the running step; a [failed] transfer keeps what it was doing
     * (`✘ Pulling layers of app:1`), since it has no result to sum up.
     */
    private fun finishCurrent(mark: String, failed: Boolean = false) {
        val step = current ?: return
        current = null
        val transfer = step.transfer
        val text = when {
            transfer == null -> step.text
            failed -> transfer.runningText
            else -> transfer.doneText()
        }
        // the mark is one column wide but longer with its colour; an unknown width (Int.MAX_VALUE) must not overflow
        val line = ProgressRenderer.clip("$mark $text", maxColumns().let { if (it == Int.MAX_VALUE) it else it + mark.length - 1 })
        // layers read from the blob cache are named with the time: `(4 cached, 0.3s)`
        val cached = transfer?.bars?.cachedLayers()?.takeIf { it > 0 }?.let { "$it cached, " }.orEmpty()
        out.print(
            "$SYNC_START${moveToTop()}$line ${gray("($cached${elapsed(step)})")}$CLEAR_TO_END_OF_LINE\n$CLEAR_TO_END_OF_SCREEN$SYNC_END",
        )
        out.flush()
        drawnLines = 0
        shownSteps++
    }

    /** Redraws the live area: the running step's line and, for a transfer, the rows of its layers. */
    private fun draw() {
        val step = current ?: return
        lastDrawNanos = System.nanoTime()
        frame = (frame + 1) % SPINNER_FRAMES.size
        val width = maxColumns()
        val transfer = step.transfer
        val counter = transfer?.let { t ->
            if (t.bars.isEmpty) {
                ""
            } else {
                t.bars.counter() + (if (t.finalizing != null && t.bars.allDone()) " · ${t.finalizing}" else "")
            }
        } ?: step.counter
        val suffix = (if (counter.isEmpty()) "" else "  $counter") + "  ${elapsed(step)}"
        // the spinner and a space take two columns; the text keeps at least half of the rest, the counter what is left
        val available = (width - 2).coerceAtLeast(1)
        val fullText = transfer?.runningText ?: step.text
        val text = ProgressRenderer.clip(fullText, maxOf(available - suffix.length, minOf(fullText.length, available / 2)))
        val shownSuffix = ProgressRenderer.clip(suffix, (available - text.length).coerceAtLeast(0))
        val lines = listOf("${yellow(SPINNER_FRAMES[frame])} $text${gray(shownSuffix)}") +
            transfer?.bars?.rows(maxLiveLines - 1).orEmpty().map { row ->
                ProgressRenderer.styleRow(ProgressRenderer.clip(clean(row), width))
            }
        val frameText = StringBuilder(SYNC_START)
        if (!cursorHidden) {
            frameText.append(HIDE_CURSOR)
            cursorHidden = true
            installShutdownHook()
        }
        frameText.append(moveToTop())
        lines.forEach { frameText.append(it).append(CLEAR_TO_END_OF_LINE).append('\n') }
        if (lines.size < drawnLines) frameText.append(CLEAR_TO_END_OF_SCREEN)
        frameText.append(SYNC_END)
        out.print(frameText)
        out.flush()
        drawnLines = lines.size
    }

    private fun moveToTop(): String = if (drawnLines > 0) "$ESC${drawnLines}A\r" else "\r"

    /** A line wider than the terminal wraps, and the cursor-up of the next frame would miss its top: one column spare. */
    private fun maxColumns(): Int = terminalWidth().let { if (it > 1) it - 1 else Int.MAX_VALUE }

    private fun elapsed(step: Step): String = String.format(Locale.ROOT, "%.1fs", (clock() - step.startedAt) / MILLIS_PER_SECOND)

    private fun restoreCursor() {
        if (!cursorHidden) return
        out.print(SHOW_CURSOR)
        out.flush()
        cursorHidden = false
    }

    private fun installShutdownHook() {
        if (shutdownHook != null) return
        // Ctrl+C ends the process without close(): the cursor must not stay hidden in the user's shell
        val hook = Thread({ synchronized(lock) { restoreCursor() } }, "kirc-progress-cursor")
        val _ = runCatching { Runtime.getRuntime().addShutdownHook(hook) }
        shutdownHook = hook
    }

    private fun ensureTicker() {
        if (frameMillis <= 0L) return
        synchronized(lock) {
            if (ticker != null || closed) return
            ticker = Thread.ofPlatform().daemon().name("kirc-progress-spinner").start {
                try {
                    while (true) {
                        Thread.sleep(frameMillis)
                        synchronized(lock) {
                            if (closed) {
                                return@start
                            } else if (current != null) {
                                draw()
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    // closed
                }
            }
        }
    }

    private fun stopTicker() {
        val thread = synchronized(lock) { ticker.also { ticker = null } } ?: return
        thread.interrupt()
        thread.join(TICKER_JOIN_MILLIS)
    }

    private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)

    private companion object {
        const val TICKER_JOIN_MILLIS = 500L
    }
}

/**
 * The live progress view of this command on stderr: shown when stderr is a terminal and neither `--quiet` nor `--json`
 * is given, nor [silent] (the command's own `--json`, `--quiet` or a machine format such as `--format plain`).
 * [report] says whether a report follows on stdout, which gets one blank line between the steps and itself.
 */
internal fun CoreSuspendingCliktCommand.progressView(silent: Boolean = false, report: Boolean = true): TerminalProgress =
    TerminalProgress(enabled = progressEnabled(silent), blankLineAfter = report)

/** Whether this command shows its progress, see [progressView]. */
internal fun CoreSuspendingCliktCommand.progressEnabled(silent: Boolean = false): Boolean {
    val global = globalConfig()
    return !silent && !global.quiet && !global.json && isStderrTerminal()
}
