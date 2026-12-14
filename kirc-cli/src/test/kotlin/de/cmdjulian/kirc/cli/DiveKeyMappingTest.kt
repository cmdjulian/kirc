package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.input.KeyboardEvent
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DiveKeyMappingTest {
    @Test
    fun `navigation and editing keys map to their dive keys`() {
        KeyboardEvent("ArrowUp").toDiveKey() shouldBe DiveKey.Up
        KeyboardEvent("ArrowDown").toDiveKey() shouldBe DiveKey.Down
        KeyboardEvent("ArrowLeft").toDiveKey() shouldBe DiveKey.Left
        KeyboardEvent("ArrowRight").toDiveKey() shouldBe DiveKey.Right
        KeyboardEvent("PageUp").toDiveKey() shouldBe DiveKey.PageUp
        KeyboardEvent("PageDown").toDiveKey() shouldBe DiveKey.PageDown
        KeyboardEvent("Home").toDiveKey() shouldBe DiveKey.Home
        KeyboardEvent("End").toDiveKey() shouldBe DiveKey.End
        KeyboardEvent("Tab").toDiveKey() shouldBe DiveKey.Tab
        KeyboardEvent("Enter").toDiveKey() shouldBe DiveKey.Enter
        KeyboardEvent("Backspace").toDiveKey() shouldBe DiveKey.Backspace
        KeyboardEvent("Escape").toDiveKey() shouldBe DiveKey.Escape
        KeyboardEvent(" ").toDiveKey() shouldBe DiveKey.Space
    }

    @Test
    fun `navigation keys ignore ctrl and shift`() {
        KeyboardEvent("ArrowUp", ctrl = true).toDiveKey() shouldBe DiveKey.Up
        KeyboardEvent("End", shift = true).toDiveKey() shouldBe DiveKey.End
    }

    @Test
    fun `the bound ctrl combinations map, other ctrl combinations are ignored`() {
        KeyboardEvent("c", ctrl = true).toDiveKey() shouldBe DiveKey.CtrlC
        KeyboardEvent("a", ctrl = true).toDiveKey() shouldBe DiveKey.CtrlA
        KeyboardEvent("u", ctrl = true).toDiveKey() shouldBe DiveKey.CtrlU
        KeyboardEvent("f", ctrl = true).toDiveKey() shouldBe DiveKey.CtrlF
        KeyboardEvent("x", ctrl = true).toDiveKey() shouldBe null
        KeyboardEvent("Enter", ctrl = true).toDiveKey() shouldBe null
        KeyboardEvent("Backspace", ctrl = true).toDiveKey() shouldBe null
    }

    @Test
    fun `printable text maps to chars, astral code points to text`() {
        KeyboardEvent("q").toDiveKey() shouldBe DiveKey.Char('q')
        KeyboardEvent("Q", shift = true).toDiveKey() shouldBe DiveKey.Char('Q')
        KeyboardEvent("/").toDiveKey() shouldBe DiveKey.Char('/')
        KeyboardEvent("ä").toDiveKey() shouldBe DiveKey.Char('ä')
        KeyboardEvent("😀").toDiveKey() shouldBe DiveKey.Text("😀")
    }

    @Test
    fun `unbound keys, alt combinations and control characters are ignored`() {
        KeyboardEvent("Delete").toDiveKey() shouldBe null
        KeyboardEvent("F1").toDiveKey() shouldBe null
        KeyboardEvent("Tab", shift = true).toDiveKey() shouldBe null
        KeyboardEvent("q", alt = true).toDiveKey() shouldBe null
        KeyboardEvent("\u009b").toDiveKey() shouldBe null
        KeyboardEvent("").toDiveKey() shouldBe null
        KeyboardEvent("ab").toDiveKey() shouldBe null
    }
}
