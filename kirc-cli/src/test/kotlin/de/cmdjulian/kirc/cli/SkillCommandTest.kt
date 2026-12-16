package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.cli.skill.SkillAgents
import de.cmdjulian.kirc.cli.skill.SkillEnvironment
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class SkillCommandTest {
    @TempDir
    lateinit var dir: Path

    private val home: Path get() = dir.resolve("home")

    /** Answers the prompts with [answers] in order, `null` when they run out; records the output. */
    private class FakeIo(private val interactive: Boolean, vararg answers: String) : SkillIo {
        private val answers = ArrayDeque(answers.toList())
        val prompts = mutableListOf<String>()
        val output = StringBuilder()

        /** The menu answers (option labels) in order; none: no menu, the prompts are typed. */
        val selections = ArrayDeque<Set<String>>()
        val menus = mutableListOf<Pair<String, Set<String>>>()

        override fun select(title: String, options: List<SelectOption>, initial: Set<Int>, multiple: Boolean): Set<Int>? {
            val answer = selections.removeFirstOrNull() ?: return null
            menus += title to initial.map { options[it].label }.toSet()
            return options.indices.filterTo(mutableSetOf()) { options[it].label in answer }
        }

        override fun interactive(): Boolean = interactive

        override fun prompt(text: String): String? {
            prompts += text
            return answers.removeFirstOrNull()
        }

        override fun out(text: String) {
            output.append(text).append('\n')
        }
    }

    private fun env(): SkillEnvironment {
        Files.createDirectories(home.resolve(".claude"))
        Files.createDirectories(home.resolve(".cursor"))
        return SkillEnvironment(home, Files.createDirectories(dir.resolve("work")), emptyMap())
    }

    private suspend fun skill(io: FakeIo, vararg args: String) {
        val environment = env()
        SkillCommand({ environment }, io, { "9.9.9" }).parse(args.toList())
    }

    private fun json(io: FakeIo): SkillOutput = Json.decodeFromString(SkillOutput.serializer(), io.output.toString())

    @Test
    fun `show prints the embedded skill with the CLI version`(): Unit = runBlocking {
        val io = FakeIo(interactive = false)

        skill(io, "show")

        io.output.toString() shouldStartWith "---\nname: kirc\n"
        io.output.toString() shouldContain "  version: \"9.9.9\"\n"
    }

    @Test
    fun `install with flags runs without prompts and writes a JSON receipt`(): Unit = runBlocking {
        val io = FakeIo(interactive = true)

        skill(io, "install", "--agent", "claude", "--agent", "copilot", "--scope", "user", "--mode", "copy", "--yes", "--json")

        io.prompts.shouldBeEmpty()
        val receipt = json(io)
        receipt.operation shouldBe "install"
        receipt.mode shouldBe "copy"
        receipt.ok.shouldBeTrue()
        receipt.dryRun.shouldBeFalse()
        receipt.detectedAgents.filter { it.detected }.map { it.id } shouldContainExactly listOf("claude", "cursor")
        receipt.steps.map { it.action } shouldContainExactly listOf("create", "create")
        receipt.steps.map { it.error }.forEach { it.shouldBeNull() }
        Files.readString(home.resolve(".copilot/skills/kirc/SKILL.md")) shouldContain "version: \"9.9.9\""
    }

    @Test
    fun `install --all-detected links the detected agents to the shared copy`(): Unit = runBlocking {
        val io = FakeIo(interactive = false)

        skill(io, "install", "--all-detected")

        io.output.toString() shouldContain "Installed the kirc skill: 3 created"
        Files.isSymbolicLink(home.resolve(".claude/skills/kirc")).shouldBeTrue()
        Files.isSymbolicLink(home.resolve(".cursor/skills/kirc")).shouldBeTrue()
        Files.isRegularFile(home.resolve(".agents/skills/kirc/SKILL.md")).shouldBeTrue()

        val again = FakeIo(interactive = false)
        skill(again, "install", "--all-detected")
        again.output.toString() shouldContain "The kirc skill is up to date: 3 unchanged"
    }

    @Test
    fun `dry-run prints the plan and changes nothing`(): Unit = runBlocking {
        val io = FakeIo(interactive = false)

        skill(io, "install", "--agent", "claude", "--dry-run", "--quiet")

        io.output.toString() shouldContain "Dry run, nothing is changed. Plan (install, user scope, symlink):"
        io.output.toString() shouldContain "~/.claude/skills/kirc -> ../../.agents/skills/kirc"
        Files.exists(home.resolve(".agents")).shouldBeFalse()

        val jsonIo = FakeIo(interactive = false)
        skill(jsonIo, "install", "--agent", "claude", "--dry-run", "--json")
        json(jsonIo).dryRun.shouldBeTrue()
        Files.exists(home.resolve(".agents")).shouldBeFalse()
    }

    @Test
    fun `without an agent and without a terminal install is a usage error`(): Unit = runBlocking {
        val error = shouldThrow<UsageError> { skill(FakeIo(interactive = false), "install") }

        error.message.orEmpty() shouldContain "--agent"
        error.message.orEmpty() shouldContain "detected: claude, cursor"
    }

    @Test
    fun `--all-detected with nothing detected fails`(): Unit = runBlocking {
        val io = FakeIo(interactive = false)
        val environment = SkillEnvironment(Files.createDirectories(home), dir, emptyMap())

        val error = shouldThrow<CliExecutionError> {
            SkillCommand({ environment }, io, { "1" }).parse(listOf("install", "--all-detected"))
        }

        error.message.orEmpty() shouldContain "no coding agent detected"
    }

    @Test
    fun `on a terminal the agents, scope and mode are picked from menus`(): Unit = runBlocking {
        val io = FakeIo(interactive = true, "")
        io.selections += setOf("project")
        io.selections += setOf("Claude Code", "OpenAI Codex")
        io.selections += setOf("copy")

        skill(io, "install")

        io.menus.map { it.first } shouldBe listOf("Install where?", "Install for which agents?", "Install how?")
        io.menus[1].second shouldBe setOf("Claude Code", "Cursor")
        io.menus[2].second shouldBe setOf("symlink")
        io.prompts shouldBe listOf("Proceed? [Y/n]: ")
        val work = dir.resolve("work")
        Files.isRegularFile(work.resolve(".claude/skills/kirc/SKILL.md")).shouldBeTrue()
        Files.isRegularFile(work.resolve(".agents/skills/kirc/SKILL.md")).shouldBeTrue()
        Files.exists(work.resolve(".cursor")).shouldBeFalse()
    }

    @Test
    fun `interactive install asks where, which and how, then confirms`(): Unit = runBlocking {
        // scope: project, agents: Claude Code and Codex by number and id, mode: copy, confirm
        val io = FakeIo(interactive = true, "project", "1, codex", "c", "")

        skill(io, "install")

        io.prompts.size shouldBe 4
        io.output.toString() shouldContain "Detected coding agents:"
        io.output.toString() shouldContain "  1) [x] Claude Code"
        io.output.toString() shouldContain "  3) [x] Cursor"
        val work = dir.resolve("work")
        Files.isRegularFile(work.resolve(".claude/skills/kirc/SKILL.md")).shouldBeTrue()
        Files.isRegularFile(work.resolve(".agents/skills/kirc/SKILL.md")).shouldBeTrue()
        Files.exists(work.resolve(".cursor")).shouldBeFalse()
    }

    @Test
    fun `interactive defaults install for the detected agents`(): Unit = runBlocking {
        val io = FakeIo(interactive = true, "", "", "", "y")

        skill(io, "install")

        Files.isSymbolicLink(home.resolve(".claude/skills/kirc")).shouldBeTrue()
        Files.isSymbolicLink(home.resolve(".cursor/skills/kirc")).shouldBeTrue()
    }

    @Test
    fun `an invalid answer is asked again`(): Unit = runBlocking {
        val io = FakeIo(interactive = true, "everywhere", "user", "42", "claude", "neither", "symlink", "yes")

        skill(io, "install")

        io.output.toString() shouldContain "Invalid answer: everywhere"
        io.output.toString() shouldContain "Invalid answer: 42"
        Files.isSymbolicLink(home.resolve(".claude/skills/kirc")).shouldBeTrue()
        Files.exists(home.resolve(".cursor/skills")).shouldBeFalse()
    }

    @Test
    fun `declining the confirmation changes nothing`(): Unit = runBlocking {
        val io = FakeIo(interactive = true, "", "all", "copy", "n")

        shouldThrow<CliExecutionError> { skill(io, "install") }.message.orEmpty() shouldContain "aborted"

        Files.exists(home.resolve(".claude/skills")).shouldBeFalse()
    }

    @Test
    fun `running out of answers changes nothing`(): Unit = runBlocking {
        shouldThrow<CliExecutionError> { skill(FakeIo(interactive = true, "nope", "nope", "nope"), "install") }
        shouldThrow<CliExecutionError> { skill(FakeIo(interactive = true), "install") }

        Files.exists(home.resolve(".agents")).shouldBeFalse()
    }

    @Test
    fun `install fails when another skill named kirc is in the way, after installing the rest`(): Unit = runBlocking {
        val foreign = Files.createDirectories(home.resolve(".cursor/skills/kirc"))
        Files.writeString(foreign.resolve("SKILL.md"), "---\nname: mine\n---\n")
        val io = FakeIo(interactive = false)

        val error = shouldThrow<CliExecutionError> { skill(io, "install", "--all-detected", "--mode", "copy", "--json") }

        error.message.orEmpty() shouldContain "~/.cursor/skills/kirc: kirc is a SKILL.md of another skill"
        json(io).ok.shouldBeFalse()
        Files.isRegularFile(home.resolve(".claude/skills/kirc/SKILL.md")).shouldBeTrue()
    }

    @Test
    fun `uninstall removes what install created`(): Unit = runBlocking {
        skill(FakeIo(interactive = false), "install", "--all-detected")
        val io = FakeIo(interactive = true, "y")

        skill(io, "uninstall")

        io.output.toString() shouldContain "Removed the kirc skill: 3 removed"
        Files.exists(home.resolve(".claude/skills/kirc")).shouldBeFalse()
        Files.exists(home.resolve(".agents/skills/kirc")).shouldBeFalse()
    }

    @Test
    fun `uninstall for one agent with a JSON receipt`(): Unit = runBlocking {
        skill(FakeIo(interactive = false), "install", "--all-detected", "--mode", "copy")
        val io = FakeIo(interactive = false)

        skill(io, "uninstall", "--agent", "cursor", "--json")

        json(io).steps.map { it.action } shouldContainExactly listOf("remove")
        Files.exists(home.resolve(".cursor/skills/kirc")).shouldBeFalse()
        Files.exists(home.resolve(".claude/skills/kirc/SKILL.md")).shouldBeTrue()
    }

    @Test
    fun `uninstall can be declined and previewed`(): Unit = runBlocking {
        skill(FakeIo(interactive = false), "install", "--agent", "claude", "--mode", "copy")

        shouldThrow<CliExecutionError> { skill(FakeIo(interactive = true, "n"), "uninstall") }
        val dry = FakeIo(interactive = false)
        skill(dry, "uninstall", "--dry-run", "--json")

        json(dry).steps.first { it.agents == listOf("claude") }.action shouldBe "remove"
        Files.exists(home.resolve(".claude/skills/kirc/SKILL.md")).shouldBeTrue()
    }

    @Test
    fun `parseAgents takes numbers, ids and all`() {
        val agents = SkillAgents.ALL

        parseAgents("1,3", agents)!!.map { it.id } shouldContainExactly listOf("claude", "cursor")
        parseAgents("gemini claude claude", agents)!!.map { it.id } shouldContainExactly listOf("gemini", "claude")
        parseAgents("ALL", agents) shouldBe agents
        parseAgents("0", agents).shouldBeNull()
        parseAgents(",", agents).shouldBeNull()
    }

    @Test
    fun `the global no-input flag makes install a usage error instead of a prompt`(): Unit = runBlocking {
        val err = ByteArrayOutputStream()

        val code = runCli(arrayOf("--no-input", "--json", "skill", "install"), PrintStream(err, true, StandardCharsets.UTF_8))

        code shouldBe 2
        err.toString(StandardCharsets.UTF_8) shouldContain "\"error\": \"usage_error\""
    }
}
