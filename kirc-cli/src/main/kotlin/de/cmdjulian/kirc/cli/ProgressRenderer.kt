package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.terminal.Terminal
import de.cmdjulian.kirc.cli.service.LayerProgress
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.image.ProgressEvent
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * The Docker-like bars of the blobs of a running transfer, one row per blob in the order they appeared: a bar with
 * percentage and bytes while it moves, `Waiting` while queued, and a `✔` with `Done`, `Cached` (read from the blob
 * cache), `Already exists` or `Mounted` when finished; the statuses start in one column.
 * [TerminalProgress] draws the rows nested under the transfer's step line and keeps the totals for the line it
 * collapses to. Not thread-safe: the owner synchronizes.
 */
internal class ProgressRenderer {
    private class BlobProgress(val key: String, val total: Long, val isLayer: Boolean) {
        var transferred: Long = 0L
        var queued: Boolean = false
        var status: String? = null
        var cached: Boolean = false
    }

    /** Blobs of the transfer in fixed insertion order. */
    private val active = LinkedHashMap<String, BlobProgress>()
    private var knownTotalBlobs: Int? = null

    /** Whether no blob reported yet. */
    val isEmpty: Boolean get() = active.isEmpty()

    /** Applies [update]; `true` when it is worth drawing at once (a blob finished, or the last one got queued). */
    fun update(update: LayerProgress): Boolean {
        update.totalBlobs?.let { knownTotalBlobs = it }
        val state = active.getOrPut(update.key) { BlobProgress(update.key, update.total, update.isLayer) }
        when (update.kind) {
            ProgressEvent.Kind.QUEUED -> if (state.status == null && state.transferred == 0L) state.queued = true

            ProgressEvent.Kind.STARTED, ProgressEvent.Kind.PROGRESS -> {
                state.queued = false
                state.transferred = update.bytes
            }

            ProgressEvent.Kind.COMPLETED -> {
                state.queued = false
                state.transferred = update.total
                state.cached = update.cached
                state.status = if (update.cached) CACHED else DONE
            }

            ProgressEvent.Kind.EXISTED -> {
                state.queued = false
                state.status = EXISTS
            }

            ProgressEvent.Kind.MOUNTED -> {
                state.queued = false
                state.status = MOUNTED
            }
        }
        val allQueued = update.kind == ProgressEvent.Kind.QUEUED && active.size >= (knownTotalBlobs ?: Int.MAX_VALUE)
        return state.status != null || allQueued
    }

    /** Whether every blob of the transfer is finished. */
    fun allDone(): Boolean {
        val completed = active.values.count { it.status != null }
        return knownTotalBlobs?.let { completed >= it } ?: (active.isNotEmpty() && completed == active.size)
    }

    /** The layers (no config blobs) of the transfer so far, queued ones included. */
    fun knownLayers(): Int = active.values.count { it.isLayer }

    /** The finished and known layers and the bytes moved so far, e.g. `3/6 · 4.1 MiB`. */
    fun counter(): String {
        val layers = active.values.filter { it.isLayer }
        return "${layers.count { it.status != null }}/${layers.size} · ${formatBytes(active.values.sumOf { it.transferred })}"
    }

    /** The layers (no config blobs) that took part (not only queued), for the line a finished transfer collapses to. */
    fun layerCount(): Int = active.values.count { it.isLayer && !(it.queued && it.status == null) }

    /** The layers of [layerCount] that were read from the blob cache. */
    fun cachedLayers(): Int = active.values.count { it.isLayer && it.cached }

    /** The size of the layers that [layerCount] counts. */
    fun layerBytes(): Long = active.values.filter { it.isLayer && !(it.queued && it.status == null) }.sumOf { it.total }

    /** The rows of the blobs, at most [budget]: with more blobs, the last row says how many are not shown. */
    fun rows(budget: Int): List<String> {
        val entries = active.values.toList()
        val shown = if (entries.size <= budget) entries.size else (budget - 1).coerceAtLeast(0)
        val keyWidth = entries.take(shown).maxOfOrNull { it.key.length } ?: 0
        val rows = entries.take(shown).map { formatLine(it, keyWidth) }
        return if (shown == entries.size) rows else rows + "  ... ${entries.size - shown} more"
    }

    companion object {
        /** Default upper bound of the redrawn area: fits standard 24-row terminals. */
        private const val BAR_WIDTH = 20

        /** The mark of a finished blob, like the `✔` of a finished step. */
        private const val FINISHED = "✔"
        private const val DONE = "$FINISHED Done"
        private const val CACHED = "$FINISHED Cached"
        private const val EXISTS = "$FINISHED Already exists"
        private const val MOUNTED = "$FINISHED Mounted"

        internal fun formatSummary(manifests: Int, blobs: Int, transferredBytes: Long, action: String): String =
            "  ${plural(manifests, "manifest")}, ${plural(blobs, "blob")}, ${formatBytes(transferredBytes)} ($transferredBytes bytes) $action"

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
        internal fun clip(line: String, maxColumns: Int): String = when {
            line.codePointCount(0, line.length) <= maxColumns -> line
            maxColumns <= 0 -> ""
            else -> line.substring(0, line.offsetByCodePoints(0, maxColumns))
        }

        private val sizeTerminal: Terminal? by lazy { runCatching { Terminal() }.getOrNull() }

        /**
         * The width of the terminal stderr (where progress goes) is attached to. Mordant measures the terminal of stdin,
         * so its answer is only used when stdin is that same terminal; with stdin redirected (`kirc copy - reg/x <
         * image.tar`) the width is asked from stderr's terminal, see [stderrTerminalWidth]. Falls back to Mordant's
         * detection (the terminal size, else `COLUMNS`, else 79 columns).
         */
        internal fun detectTerminalWidth(): Int {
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

        /**
         * [row] (one of [rows], made terminal-safe) with colors: the `✔` of a finished blob green, and a blob read
         * from the cache dimmed, as it was not downloaded.
         */
        internal fun styleRow(row: String): String {
            val at = row.indexOf(": $FINISHED ")
            if (at < 0) return row
            val head = row.substring(0, at + 2)
            val status = row.substring(at + 2 + FINISHED.length)
            val styled = if (status.trimStart() == CACHED.removePrefix("$FINISHED ")) gray(status) else status
            return "$head${green(FINISHED)}$styled"
        }

        private fun formatLine(state: BlobProgress, keyWidth: Int): String {
            val key = "${state.key}:".padEnd(keyWidth + 1)
            val status = state.status
            if (status != null) return "  $key $status"
            if (state.queued) return "  $key Waiting"
            val total = state.total
            if (total <= 0L) return "  $key ${formatBytes(state.transferred)}"
            val ratio = (state.transferred.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
            val filled = (ratio * BAR_WIDTH).toInt()
            val bar = "=".repeat(filled) + if (filled < BAR_WIDTH) ">" + " ".repeat(BAR_WIDTH - filled - 1) else ""
            val pct = (ratio * 100).toInt()
            return "  $key [$bar] %3d%% %s / %s".format(Locale.ROOT, pct, formatBytes(state.transferred), formatBytes(total))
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
