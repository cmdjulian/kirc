package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.input.KeyboardEvent
import com.github.ajalt.mordant.terminal.Terminal
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class SelectMenuTest {
    private val agents =
        listOf(SelectOption("Claude Code", "~/.claude/skills"), SelectOption("Codex", "~/.agents/skills"), SelectOption("Cursor"))

    private fun SelectMenu.press(vararg keys: SelectKey): SelectMenu.Outcome = keys.map(::handle).last()

    @Test
    fun `space toggles the highlighted row and enter confirms the checked ones`() {
        val menu = SelectMenu(agents, initial = setOf(0, 2), multiple = true)
        menu.selected shouldBe setOf(0, 2)
        menu.press(SelectKey.DOWN, SelectKey.TOGGLE) shouldBe SelectMenu.Outcome.Pending
        menu.press(SelectKey.UP, SelectKey.TOGGLE)
        menu.selected shouldBe setOf(1, 2)
        menu.press(SelectKey.CONFIRM) shouldBe SelectMenu.Outcome.Done(setOf(1, 2))
    }

    @Test
    fun `the cursor wraps around and a selects all or none`() {
        val menu = SelectMenu(agents, initial = emptySet(), multiple = true)
        menu.press(SelectKey.UP)
        menu.cursor shouldBe 2
        menu.press(SelectKey.DOWN)
        menu.cursor shouldBe 0
        menu.press(SelectKey.ALL)
        menu.selected shouldBe setOf(0, 1, 2)
        menu.press(SelectKey.ALL)
        menu.selected shouldBe emptySet()
    }

    @Test
    fun `nothing checked cannot be confirmed`() {
        val menu = SelectMenu(agents, initial = emptySet(), multiple = true)
        menu.press(SelectKey.CONFIRM) shouldBe SelectMenu.Outcome.Pending
        menu.lines().last() shouldContain "Select at least one"
        menu.press(SelectKey.DOWN)
        menu.lines().last() shouldNotContain "Select at least one"
    }

    @Test
    fun `a single choice starts on the preselected row and takes the highlighted one`() {
        val menu = SelectMenu(agents, initial = setOf(1), multiple = false)
        menu.cursor shouldBe 1
        menu.press(SelectKey.ALL)
        menu.press(SelectKey.DOWN, SelectKey.CONFIRM) shouldBe SelectMenu.Outcome.Done(setOf(2))
        SelectMenu(agents, initial = emptySet(), multiple = false).press(SelectKey.TOGGLE) shouldBe SelectMenu.Outcome.Done(setOf(0))
        SelectMenu(agents, initial = setOf(0), multiple = false).press(SelectKey.CANCEL) shouldBe SelectMenu.Outcome.Cancelled
    }

    @Test
    fun `the rows show the cursor, the boxes and the details`() {
        val lines = SelectMenu(agents, initial = setOf(1), multiple = true).lines()
        lines.size shouldBe 4
        lines[0] shouldContain "> [ ] Claude Code"
        lines[0] shouldContain "~/.claude/skills"
        lines[1] shouldContain "  [x] Codex      "
        lines[3] shouldContain "space toggle"
        SelectMenu(agents, initial = setOf(0), multiple = false).lines()[0] shouldContain "> Claude Code"
    }

    @Test
    fun `keys map to menu actions`() {
        KeyboardEvent("ArrowUp").toSelectKey() shouldBe SelectKey.UP
        KeyboardEvent("k").toSelectKey() shouldBe SelectKey.UP
        KeyboardEvent("ArrowDown").toSelectKey() shouldBe SelectKey.DOWN
        KeyboardEvent("j").toSelectKey() shouldBe SelectKey.DOWN
        KeyboardEvent("Tab").toSelectKey() shouldBe SelectKey.DOWN
        KeyboardEvent(" ").toSelectKey() shouldBe SelectKey.TOGGLE
        KeyboardEvent("a").toSelectKey() shouldBe SelectKey.ALL
        KeyboardEvent("Enter").toSelectKey() shouldBe SelectKey.CONFIRM
        KeyboardEvent("Escape").toSelectKey() shouldBe SelectKey.CANCEL
        KeyboardEvent("q").toSelectKey() shouldBe SelectKey.CANCEL
        KeyboardEvent("c", ctrl = true).toSelectKey() shouldBe SelectKey.CANCEL
        KeyboardEvent("d", ctrl = true).toSelectKey() shouldBe SelectKey.CANCEL
        KeyboardEvent("x", ctrl = true).toSelectKey().shouldBeNull()
        KeyboardEvent("k", alt = true).toSelectKey().shouldBeNull()
        KeyboardEvent("z").toSelectKey().shouldBeNull()
    }

    @Test
    fun `a run of keys is applied in order`() {
        // down, space, space, down, space, enter
        val keys = ArrayDeque("j  j ".map { KeyboardEvent(it.toString()) } + KeyboardEvent("Enter"))
        val menu = SelectMenu(agents, setOf(0), multiple = true)
        val next = { keys.removeFirstOrNull()?.toSelectKey() }
        runSelectMenu("Agents?", menu, next, PrintStream(ByteArrayOutputStream())) shouldBe setOf(0, 2)
    }

    @Test
    fun `the menu is redrawn in place and replaced by the answer`() {
        val bytes = ByteArrayOutputStream()
        val keys = ArrayDeque(listOf(SelectKey.DOWN, SelectKey.TOGGLE, SelectKey.CONFIRM))
        val menu = SelectMenu(agents, setOf(0), multiple = true)
        val chosen = runSelectMenu("Agents?", menu, keys::removeFirstOrNull, PrintStream(bytes))
        chosen shouldBe setOf(0, 1)
        val out = bytes.toString()
        out shouldContain "\u001B[?25l"
        out shouldContain "\u001B[5A\r\u001B[J"
        out shouldEndWith "Agents? Claude Code, Codex\r\n\u001B[?25h"
    }

    @Test
    fun `cancelling or the end of input answers nothing`() {
        val bytes = ByteArrayOutputStream()
        runSelectMenu("Where?", SelectMenu(agents, setOf(0), multiple = false), { SelectKey.CANCEL }, PrintStream(bytes)).shouldBeNull()
        bytes.toString() shouldContain "cancelled"
        val single = SelectMenu(agents, setOf(0), multiple = false)
        runSelectMenu("Where?", single, { null }, PrintStream(ByteArrayOutputStream())).shouldBeNull()
    }

    @Test
    fun `the default terminal io has no menu without a terminal`() {
        // the tests run without a terminal on stdin, so the caller falls back to the typed prompt
        SkillIo.Default.select("x", agents, emptySet(), multiple = true).shouldBeNull()
        runSelectMenuOnTerminal(Terminal(), "x", SelectMenu(agents, emptySet(), multiple = true), System.out).shouldBeNull()
    }
}
