package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import de.cmdjulian.kirc.cli.supplychain.StepProgress
import java.io.PrintStream
import java.util.Locale

private val SPINNER_FRAMES = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")
private const val FRAME_MILLIS = 80L
private const val MILLIS_PER_SECOND = 1000.0

/** Erases the current terminal line and returns the cursor to its start. */
private const val CLEAR_LINE = "\r\u001b[2K"

/**
 * Shows the steps of a [StepProgress] on [out] like a checklist: finished steps as `✔ step (1.2s)` lines, the running
 * one with a spinner, its counter and the time so far. [enabled] false (stderr no terminal, `--quiet`, `--json`)
 * shows nothing. [close] finishes the last step; call [fail] first when the operation failed.
 */
internal class StepSpinner(
    private val enabled: Boolean = isStderrTerminal(),
    private val out: PrintStream = System.err,
    private val clock: () -> Long = System::currentTimeMillis,
) : StepProgress,
    AutoCloseable {
    private val lock = Any()
    private var current: String? = null
    private var counter: String = ""
    private var startedAt = 0L
    private var frame = 0
    private var closed = false
    private val ticker: Thread? = if (enabled) {
        Thread.ofPlatform().daemon().name("kirc-steps").start {
            try {
                while (true) {
                    Thread.sleep(FRAME_MILLIS)
                    synchronized(lock) { if (!closed) redraw() else return@start }
                }
            } catch (_: InterruptedException) {
                // closed
            }
        }
    } else {
        null
    }

    override fun step(text: String) {
        if (!enabled) return
        synchronized(lock) {
            if (closed) return
            finishCurrent(green("✔"))
            current = sanitizeForTerminal(text, whitespaceAsSpace = true)
            counter = ""
            startedAt = clock()
            redraw()
        }
    }

    override fun advance(done: Int, total: Int) {
        if (!enabled) return
        synchronized(lock) {
            counter = " $done/$total"
            redraw()
        }
    }

    /** Marks the running step as failed; [close] then leaves it as `✘ step`. */
    fun fail() {
        if (!enabled) return
        synchronized(lock) {
            finishCurrent(red("✘"))
            closed = true
        }
        ticker?.interrupt()
    }

    override fun close() {
        if (!enabled) return
        synchronized(lock) {
            if (!closed) finishCurrent(green("✔"))
            closed = true
        }
        ticker?.interrupt()
    }

    /** Runs [block], marking the running step failed if it throws, and closes. */
    inline fun <T> track(block: (StepSpinner) -> T): T {
        try {
            return block(this)
        } catch (e: Throwable) {
            fail()
            throw e
        } finally {
            close()
        }
    }

    private fun finishCurrent(mark: String) {
        val text = current ?: return
        out.print("$CLEAR_LINE$mark $text ${gray("(${elapsed()})")}\n")
        out.flush()
        current = null
    }

    private fun redraw() {
        val text = current ?: return
        frame = (frame + 1) % SPINNER_FRAMES.size
        out.print("$CLEAR_LINE${yellow(SPINNER_FRAMES[frame])} $text${gray("$counter  ${elapsed()}")}")
        out.flush()
    }

    private fun elapsed(): String = String.format(Locale.ROOT, "%.1fs", (clock() - startedAt) / MILLIS_PER_SECOND)
}
