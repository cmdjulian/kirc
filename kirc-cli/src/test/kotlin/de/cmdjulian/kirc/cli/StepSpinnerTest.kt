package de.cmdjulian.kirc.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class StepSpinnerTest {
    private val ansi = Regex("\u001b\\[[0-9;]*[A-Za-z]")

    /** The lines [StepSpinner] leaves on the terminal: redraws (after `\r`) replaced by what came last. */
    private fun finalLines(out: ByteArrayOutputStream): List<String> =
        out.toString(Charsets.UTF_8).replace(ansi, "").split('\n').map { it.substringAfterLast('\r') }.filter { it.isNotBlank() }

    @Test
    fun `finished steps stay as a checklist with their durations`() {
        val out = ByteArrayOutputStream()
        var now = 0L
        StepSpinner(enabled = true, out = PrintStream(out, true, Charsets.UTF_8), clock = { now }).track { steps ->
            steps.step("Resolving app:1")
            now += 1200
            steps.step("Fetching the details of 3 vulnerabilities")
            steps.advance(2, 3)
            now += 300
        }

        finalLines(out) shouldBe listOf("✔ Resolving app:1 (1.2s)", "✔ Fetching the details of 3 vulnerabilities (0.3s)")
        out.toString(Charsets.UTF_8) shouldContain "2/3"
    }

    @Test
    fun `a failing operation marks the running step failed`() {
        val out = ByteArrayOutputStream()
        val spinner = StepSpinner(enabled = true, out = PrintStream(out, true, Charsets.UTF_8), clock = { 0L })

        shouldThrow<IllegalStateException> {
            spinner.track { steps ->
                steps.step("Querying OSV for 4 packages")
                error("OSV is down")
            }
        }

        finalLines(out) shouldBe listOf("✘ Querying OSV for 4 packages (0.0s)")
        spinner.step("after close")
        out.toString(Charsets.UTF_8) shouldNotContain "after close"
    }

    @Test
    fun `a disabled spinner prints nothing`() {
        val out = ByteArrayOutputStream()
        StepSpinner(enabled = false, out = PrintStream(out, true, Charsets.UTF_8)).track { steps ->
            steps.step("Resolving app:1")
            steps.advance(1, 2)
        }
        out.size() shouldBe 0
    }
}
