package de.cmdjulian.kirc.cli

import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines

/**
 * Checks the order of the steps in the `jreleaser` job of `.github/workflows/release.yml` for the monthly release,
 * which JReleaser creates as a draft: the Homebrew formula and the Scoop manifest point at the release's download URLs,
 * which return 404 while the release is a draft, so they are published only after the draft is.
 */
class ReleaseWorkflowTest {
    @Test
    fun `the monthly JReleaser run leaves out the Homebrew and Scoop packagers`() {
        val run = step("Run JReleaser")

        withClue(run) {
            run shouldContain "inputs.tag_name != '' && '--exclude-packager brew --exclude-packager scoop'"
        }
    }

    @Test
    fun `the Homebrew formula and Scoop manifest are published after the draft release`() {
        val steps = jreleaserSteps()
        val publishDraft = steps.indexOfFirst { it.name.startsWith("Publish the draft release") }
        val packagers = steps.indexOfFirst { it.name.startsWith("Publish the Homebrew formula and Scoop manifest") }

        publishDraft shouldNotBe -1
        packagers shouldNotBe -1
        packagers shouldBeGreaterThan publishDraft
        val step = steps[packagers].text
        withClue(step) {
            step shouldContain "if: \${{ inputs.tag_name != '' }}"
            step shouldContain "jreleaser/release-action@"
            step shouldContain "publish --basedir"
            step shouldContain "--packager brew --packager scoop"
            step shouldContain "JRELEASER_HOMEBREW_GITHUB_TOKEN"
            step shouldContain "JRELEASER_SCOOP_GITHUB_TOKEN"
            // a publish that runs even when the draft could not be published would point at 404 downloads again
            step shouldNotContain "always()"
        }
    }

    private class Step(val name: String, val text: String)

    private fun step(name: String): String = jreleaserSteps().first { it.name == name }.text

    /** The steps of the `jreleaser` job, each with its name and its lines. */
    private fun jreleaserSteps(): List<Step> {
        val workflow = generateSequence(Path("").toAbsolutePath()) { it.parent }
            .map { it.resolve(".github/workflows/release.yml") }
            .first { it.exists() }
        val lines = workflow.readLines()
        val start = lines.indexOf("  jreleaser:")
        start shouldNotBe -1
        val job = lines.drop(start + 1).takeWhile { it.isBlank() || it.startsWith("    ") || it.startsWith("   #") }
        val steps = mutableListOf<MutableList<String>>()
        job.dropWhile { it != "    steps:" }.drop(1).forEach { line ->
            if (line.startsWith("      - ")) steps += mutableListOf(line) else steps.lastOrNull()?.add(line)
        }
        return steps.map { step ->
            val name = step.firstNotNullOfOrNull { Regex("""^ {6}[- ] name: (.*)$""").find(it)?.groupValues?.get(1) }.orEmpty()
            Step(name, step.joinToString("\n"))
        }
    }
}
