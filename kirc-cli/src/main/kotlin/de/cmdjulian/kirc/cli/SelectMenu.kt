package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.input.KeyboardEvent
import com.github.ajalt.mordant.input.enterRawModeOrNull
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.terminal.Terminal
import java.io.PrintStream

/** One entry of a [SelectMenu]: what it is called and, dimmed after it, a detail such as a directory. */
internal data class SelectOption(val label: String, val detail: String = "")

/** The keys a [SelectMenu] reacts to. */
internal enum class SelectKey { UP, DOWN, TOGGLE, ALL, CONFIRM, CANCEL }

/**
 * Picking one ([multiple] `false`) or several of [options] with the keyboard: the state only, so it is tested without a
 * terminal. [runSelectMenu] draws it and feeds it keys.
 */
internal class SelectMenu(private val options: List<SelectOption>, initial: Set<Int>, private val multiple: Boolean) {
    /** What a key led to: keep going, the chosen indices, or cancelled. */
    sealed interface Outcome {
        data object Pending : Outcome

        data class Done(val selected: Set<Int>) : Outcome

        data object Cancelled : Outcome
    }

    init {
        require(options.isNotEmpty()) { "a menu needs at least one option" }
    }

    private val checked: MutableSet<Int> = initial.filterTo(sortedSetOf()) { it in options.indices }

    /** The highlighted row: the first preselected one of a single choice, the first row otherwise. */
    var cursor: Int = if (multiple) 0 else checked.firstOrNull() ?: 0
        private set

    private var warning: String? = null

    /** The indices chosen so far: the checked rows, or the highlighted row of a single choice. */
    val selected: Set<Int> get() = if (multiple) checked.toSortedSet() else setOf(cursor)

    /** Applies [key]. */
    fun handle(key: SelectKey): Outcome {
        warning = null
        when (key) {
            SelectKey.UP -> cursor = (cursor - 1 + options.size) % options.size

            SelectKey.DOWN -> cursor = (cursor + 1) % options.size

            SelectKey.TOGGLE -> {
                if (!multiple) return Outcome.Done(selected)
                if (!checked.remove(cursor)) checked += cursor
            }

            SelectKey.ALL -> if (multiple) {
                if (checked.size == options.size) checked.clear() else checked += options.indices
            }

            SelectKey.CONFIRM -> {
                if (selected.isNotEmpty()) return Outcome.Done(selected)
                warning = "Select at least one with space"
            }

            SelectKey.CANCEL -> return Outcome.Cancelled
        }
        return Outcome.Pending
    }

    /** The rows to draw: one per option, then a line with the keys (or what is wrong). */
    fun lines(): List<String> {
        val width = options.maxOf { it.label.length }
        val rows = options.mapIndexed { index, option ->
            val pointer = if (index == cursor) ">" else " "
            val box = if (!multiple) {
                ""
            } else if (index in checked) {
                "[x] "
            } else {
                "[ ] "
            }
            val label = if (option.detail.isEmpty()) option.label else option.label.padEnd(width)
            val row = "$pointer $box$label"
            val styled = if (index == cursor) cyan(row) else row
            if (option.detail.isEmpty()) styled else "$styled  ${gray(option.detail)}"
        }
        val help = if (multiple) {
            "up/down move, space toggle, a all/none, enter confirm, esc cancel"
        } else {
            "up/down move, enter select, esc cancel"
        }
        return rows + gray(warning ?: help)
    }

    /** The labels of [indices], for the line that replaces the menu once it is answered. */
    fun labels(indices: Set<Int>): String = indices.sorted().joinToString { options[it].label }
}

/** The [SelectKey] this key stands for, `null` for keys a menu ignores. Ctrl+C and Ctrl+D cancel (raw mode sends no signal). */
internal fun KeyboardEvent.toSelectKey(): SelectKey? {
    if (alt) return null
    if (ctrl) return if (key == "c" || key == "d") SelectKey.CANCEL else null
    return when (key) {
        "ArrowUp", "k" -> SelectKey.UP
        "ArrowDown", "j", "Tab" -> SelectKey.DOWN
        " " -> SelectKey.TOGGLE
        "a" -> SelectKey.ALL
        "Enter" -> SelectKey.CONFIRM
        "Escape", "q" -> SelectKey.CANCEL
        else -> null
    }
}

/**
 * Runs [menu] on [terminal] in raw mode (Mordant: termios on POSIX, the console API on Windows) and returns the chosen
 * indices, an empty set when cancelled; `null` when the terminal cannot switch to raw mode.
 */
internal fun runSelectMenuOnTerminal(terminal: Terminal, title: String, menu: SelectMenu, out: PrintStream): Set<Int>? {
    if (!terminal.terminalInfo.inputInteractive || !terminal.terminalInfo.outputInteractive) return null
    val rawMode = runCatching { terminal.enterRawModeOrNull() }.getOrNull() ?: return null
    return rawMode.use { scope ->
        fun next(): SelectKey {
            while (true) scope.readKey().toSelectKey()?.let { return it }
        }
        runSelectMenu(title, menu, ::next, out).orEmpty()
    }
}

private const val ESC = "\u001B"
private const val HIDE_CURSOR = "$ESC[?25l"
private const val SHOW_CURSOR = "$ESC[?25h"

/** Moves up [lines] lines to the start of the first one and clears from there to the end of the screen. */
private fun erase(lines: Int): String = if (lines == 0) "" else "$ESC[${lines}A\r$ESC[J"

/**
 * Draws [menu] under [title] on [out] and redraws it in place after every key from [keys] (`null`: the input ended)
 * until it is answered. The menu is then replaced by `title labels`. Lines end in `\r\n`, as the terminal is in raw
 * mode. Returns the chosen indices, `null` when cancelled.
 */
internal fun runSelectMenu(title: String, menu: SelectMenu, keys: () -> SelectKey?, out: PrintStream): Set<Int>? {
    out.print(HIDE_CURSOR)
    var drawn = 0
    try {
        while (true) {
            val frame = listOf(title) + menu.lines()
            out.print(erase(drawn))
            frame.forEach { out.print("$it\r\n") }
            out.flush()
            drawn = frame.size
            val outcome = keys()?.let(menu::handle) ?: SelectMenu.Outcome.Cancelled
            when (outcome) {
                is SelectMenu.Outcome.Done -> {
                    out.print(erase(drawn) + "$title ${menu.labels(outcome.selected)}\r\n")
                    return outcome.selected
                }

                SelectMenu.Outcome.Cancelled -> {
                    out.print(erase(drawn) + "$title ${gray("cancelled")}\r\n")
                    return null
                }

                SelectMenu.Outcome.Pending -> Unit
            }
        }
    } finally {
        out.print(SHOW_CURSOR)
        out.flush()
    }
}
