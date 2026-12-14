package de.cmdjulian.kirc.cli

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

/**
 * Runs the `check` step of `.github/workflows/monthly-release.yml` with bash in a scratch git repository and a stub
 * `gh` that records the tag it would create, so the tag selection is tested without GitHub.
 */
class MonthlyReleaseWorkflowTest {
    @TempDir
    lateinit var dir: Path

    private class Outcome(val exitCode: Int, val output: String, val githubOutput: String, val ghCalls: String)

    @Test
    fun `next patch release is based on the latest final tag`() {
        val repo = repo("v2.1.4", "v2.1.5")

        val outcome = runCheck(repo)

        outcome.exitCode shouldBe 0
        outcome.githubOutput shouldContain "should_release=true"
        outcome.githubOutput shouldContain "tag_name=v2.1.6"
        outcome.ghCalls shouldContain "api repos/example/kirc/git/refs -f ref=refs/tags/v2.1.6 -f sha="
    }

    @Test
    fun `final versions are compared numerically, not as text`() {
        val repo = repo("v2.1.9", "v2.1.10")

        val outcome = runCheck(repo)

        outcome.githubOutput shouldContain "tag_name=v2.1.11"
    }

    @Test
    fun `a pending prerelease after the latest final tag skips the monthly release`() {
        val repo = repo("v2.1.5", "v2.2.0-RC1")

        val outcome = runCheck(repo)

        outcome.exitCode shouldBe 0
        outcome.githubOutput shouldContain "should_release=false"
        outcome.githubOutput shouldNotContainTag "v2.2.1"
        outcome.ghCalls shouldBe ""
        outcome.output shouldContain "v2.2.0-RC1"
    }

    @Test
    fun `a prerelease of an already released version does not block the next patch`() {
        val repo = repo("v2.1.5-RC1", "v2.1.5")

        val outcome = runCheck(repo)

        outcome.githubOutput shouldContain "tag_name=v2.1.6"
    }

    @Test
    fun `no new commits since the latest final tag skips the release`() {
        val repo = repo("v2.1.5")

        val outcome = runCheck(repo, commitAfterTags = false)

        outcome.exitCode shouldBe 0
        outcome.githubOutput shouldContain "should_release=false"
        outcome.ghCalls shouldBe ""
    }

    @Test
    fun `without any final tag the workflow fails instead of releasing a prerelease patch`() {
        val repo = repo("v2.0.0-RC1")

        val outcome = runCheck(repo)

        outcome.exitCode shouldNotBe 0
        outcome.githubOutput shouldBe ""
        outcome.ghCalls shouldBe ""
    }

    private infix fun String.shouldNotContainTag(tag: String) {
        contains("tag_name=$tag") shouldBe false
    }

    private fun repo(vararg tags: String): Path {
        val repo = dir.resolve("repo").createDirectories()
        git(repo, "init", "-q", "-b", "main")
        git(repo, "config", "user.email", "test@example.invalid")
        git(repo, "config", "user.name", "test")
        git(repo, "config", "commit.gpgsign", "false")
        git(repo, "config", "tag.gpgsign", "false")
        for (tag in tags) {
            git(repo, "commit", "-q", "--allow-empty", "-m", "release $tag")
            git(repo, "tag", tag)
        }
        return repo
    }

    private fun runCheck(repo: Path, commitAfterTags: Boolean = true): Outcome {
        if (commitAfterTags) git(repo, "commit", "-q", "--allow-empty", "-m", "fix: something")

        val bin = dir.resolve("bin").createDirectories()
        val ghLog = dir.resolve("gh.log").also { it.writeText("") }
        bin.resolve("gh").apply {
            writeText("#!/bin/sh\necho \"\$*\" >> \"\$GH_LOG\"\n")
            setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        val githubOutput = dir.resolve("github-output").also { it.writeText("") }
        val script = dir.resolve("check.sh").also { it.writeText(checkStepScript()) }

        // the shell GitHub Actions uses for `run:` steps
        val process = ProcessBuilder("bash", "--noprofile", "--norc", "-eo", "pipefail", script.toString())
            .directory(repo.toFile())
            .redirectErrorStream(true)
            .apply {
                environment()["PATH"] = "$bin:${System.getenv("PATH")}"
                environment()["GH_LOG"] = ghLog.toString()
                environment()["GITHUB_OUTPUT"] = githubOutput.toString()
                environment()["GH_TOKEN"] = "unused"
                environment()["GITHUB_REPOSITORY"] = "example/kirc"
            }.start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(1, TimeUnit.MINUTES) shouldBe true
        return Outcome(process.exitValue(), output, githubOutput.readText(), ghLog.readText().trim())
    }

    private fun git(repo: Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", *args))
            .directory(repo.toFile())
            .redirectErrorStream(true)
            .apply { environment()["GIT_CONFIG_GLOBAL"] = "/dev/null" }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(1, TimeUnit.MINUTES) shouldBe true
        withClue(output) { process.exitValue() shouldBe 0 }
    }

    /** The `run: |` block of the step with `id: check`, with its YAML indentation removed. */
    private fun checkStepScript(): String {
        val workflow = generateSequence(Path("").toAbsolutePath()) { it.parent }
            .map { it.resolve(".github/workflows/monthly-release.yml") }
            .first { it.exists() }
        val lines = workflow.readLines()
        val step = lines.indexOfFirst { it.trim() == "id: check" }
        step shouldNotBe -1
        val run = (step until lines.size).first { lines[it].trim() == "run: |" }
        val body = lines.drop(run + 1)
        val indent = body.first { it.isNotBlank() }.takeWhile { it == ' ' }.length
        return body
            .takeWhile { it.isBlank() || it.takeWhile { c -> c == ' ' }.length >= indent }
            .joinToString("\n", postfix = "\n") { if (it.isBlank()) "" else it.substring(indent) }
    }
}
