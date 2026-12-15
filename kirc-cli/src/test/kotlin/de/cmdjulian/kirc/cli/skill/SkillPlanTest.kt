package de.cmdjulian.kirc.cli.skill

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

class SkillPlanTest {
    @TempDir
    lateinit var dir: Path

    private val home: Path get() = dir.resolve("home")
    private val content = "---\nname: kirc\ndescription: test\nmetadata:\n  version: \"1\"\n---\nbody\n"
    private val newer = content.replace("\"1\"", "\"2\"")

    private fun env(): SkillEnvironment {
        val work = Files.createDirectories(dir.resolve("repo/sub"))
        Files.createDirectories(dir.resolve("repo/.git"))
        Files.createDirectories(home)
        return SkillEnvironment(home, work, emptyMap())
    }

    private fun agents(vararg ids: String): List<SkillAgent> = ids.map { SkillAgents.byId(it)!! }

    private fun install(mode: SkillMode, vararg ids: String, scope: SkillScope = SkillScope.USER, skill: String = content): SkillPlan =
        planInstall(env(), agents(*ids), scope, mode, skill)

    private fun SkillPlan.actions(): List<Pair<String, SkillAction>> = steps.map { home.relativize(it.path).toString() to it.action }

    private fun run(plan: SkillPlan): List<SkillStepResult> = executePlan(plan).onEach { it.error.shouldBeNull() }

    private fun skillAt(path: String): String = Files.readString(home.resolve(path).resolve("SKILL.md"))

    @Test
    fun `copy mode writes one copy per skills directory and a second run changes nothing`() {
        val plan = install(SkillMode.COPY, "claude", "cursor")
        plan.actions() shouldContainExactly listOf(".claude/skills/kirc" to SkillAction.CREATE, ".cursor/skills/kirc" to SkillAction.CREATE)
        plan.noChanges.shouldBeFalse()

        run(plan)

        Files.isSymbolicLink(home.resolve(".claude/skills/kirc")).shouldBeFalse()
        skillAt(".claude/skills/kirc") shouldBe content
        skillAt(".cursor/skills/kirc") shouldBe content
        val again = install(SkillMode.COPY, "claude", "cursor")
        again.actions().map { it.second } shouldContainExactly listOf(SkillAction.UNCHANGED, SkillAction.UNCHANGED)
        again.noChanges.shouldBeTrue()
    }

    @Test
    fun `the copy is readable by everyone like any other file`() {
        run(install(SkillMode.COPY, "claude"))

        Files.getPosixFilePermissions(home.resolve(".claude/skills/kirc/SKILL.md")) shouldContain PosixFilePermission.OTHERS_READ
        Files.list(home.resolve(".claude/skills/kirc")).use { it.count() } shouldBe 1L
    }

    @Test
    fun `a new CLI version updates the copy`() {
        run(install(SkillMode.COPY, "claude"))

        val plan = install(SkillMode.COPY, "claude", skill = newer)
        plan.actions() shouldContainExactly listOf(".claude/skills/kirc" to SkillAction.UPDATE)
        run(plan)

        skillAt(".claude/skills/kirc") shouldBe newer
    }

    @Test
    fun `agents that read the same directory share one step`() {
        val plan = install(SkillMode.COPY, "codex", "agents", "claude")

        plan.steps.map { it.agents } shouldContainExactly listOf(listOf("codex", "agents"), listOf("claude"))
    }

    @Test
    fun `a skills directory linked to another one is the same directory`() {
        Files.createDirectories(home.resolve(".agents/skills"))
        Files.createDirectories(home.resolve(".claude"))
        Files.createSymbolicLink(home.resolve(".claude/skills"), Path.of("../.agents/skills"))

        val plan = install(SkillMode.SYMLINK, "claude", "codex")

        plan.steps.map { it.agents } shouldContainExactly listOf(listOf("claude", "codex"))
        plan.steps.single().kind shouldBe SkillEntryKind.COPY
    }

    @Test
    fun `symlink mode keeps one copy in the shared directory and links the others to it`() {
        val plan = install(SkillMode.SYMLINK, "claude", "opencode")
        plan.actions() shouldContainExactly listOf(
            ".agents/skills/kirc" to SkillAction.CREATE,
            ".claude/skills/kirc" to SkillAction.CREATE,
            ".config/opencode/skills/kirc" to SkillAction.CREATE,
        )
        plan.steps[0].agents.shouldBeEmpty()

        run(plan)

        Files.readSymbolicLink(home.resolve(".claude/skills/kirc")) shouldBe Path.of("../../.agents/skills/kirc")
        Files.readSymbolicLink(home.resolve(".config/opencode/skills/kirc")) shouldBe Path.of("../../../.agents/skills/kirc")
        skillAt(".claude/skills/kirc") shouldBe content
        install(SkillMode.SYMLINK, "claude", "opencode").noChanges.shouldBeTrue()

        // an update rewrites the one shared copy and leaves the links alone
        val update = install(SkillMode.SYMLINK, "claude", "opencode", skill = newer)
        update.actions().map { it.second } shouldContainExactly listOf(SkillAction.UPDATE, SkillAction.UNCHANGED, SkillAction.UNCHANGED)
        run(update)
        skillAt(".config/opencode/skills/kirc") shouldBe newer
    }

    @Test
    fun `switching modes replaces links with copies and copies with links`() {
        run(install(SkillMode.SYMLINK, "claude"))

        val toCopy = install(SkillMode.COPY, "claude")
        toCopy.steps.single().action shouldBe SkillAction.UPDATE
        toCopy.steps.single().note.shouldNotBeNull() shouldContain "symlink"
        run(toCopy)
        Files.isSymbolicLink(home.resolve(".claude/skills/kirc")).shouldBeFalse()
        skillAt(".claude/skills/kirc") shouldBe content

        val toLink = install(SkillMode.SYMLINK, "claude")
        toLink.actions() shouldContainExactly
            listOf(".agents/skills/kirc" to SkillAction.UNCHANGED, ".claude/skills/kirc" to SkillAction.UPDATE)
        run(toLink)
        Files.isSymbolicLink(home.resolve(".claude/skills/kirc")).shouldBeTrue()
    }

    @Test
    fun `a link to somewhere else is pointed to the shared copy, a dangling one too`() {
        val other = Files.createDirectories(dir.resolve("old/kirc"))
        Files.writeString(other.resolve("SKILL.md"), content)
        Files.createDirectories(home.resolve(".claude/skills"))
        Files.createSymbolicLink(home.resolve(".claude/skills/kirc"), other)
        Files.createDirectories(home.resolve(".cursor/skills"))
        Files.createSymbolicLink(home.resolve(".cursor/skills/kirc"), Path.of("../gone/kirc"))

        val plan = install(SkillMode.SYMLINK, "claude", "cursor")
        plan.actions().drop(1).map { it.second } shouldContainExactly listOf(SkillAction.UPDATE, SkillAction.UPDATE)
        run(plan)

        Files.readSymbolicLink(home.resolve(".claude/skills/kirc")) shouldBe Path.of("../../.agents/skills/kirc")
        Files.readSymbolicLink(home.resolve(".cursor/skills/kirc")) shouldBe Path.of("../../.agents/skills/kirc")
        Files.readString(other.resolve("SKILL.md")) shouldBe content
    }

    @Test
    fun `another skill named kirc is never touched`() {
        val foreign = Files.createDirectories(home.resolve(".claude/skills/kirc"))
        Files.writeString(foreign.resolve("SKILL.md"), "---\nname: something-else\n---\n")
        Files.createDirectories(home.resolve(".cursor/skills"))
        Files.writeString(home.resolve(".cursor/skills/kirc"), "a file")
        Files.createDirectories(home.resolve(".gemini/skills/kirc"))

        val plan = install(SkillMode.COPY, "claude", "cursor", "gemini")
        plan.steps.map { it.action } shouldContainExactly listOf(SkillAction.SKIP, SkillAction.SKIP, SkillAction.SKIP)
        plan.steps.all { it.failure }.shouldBeTrue()
        plan.steps.map { it.note.orEmpty() }.joinToString() shouldContain "another skill"
        executePlan(plan).all { it.failed }.shouldBeTrue()

        Files.readString(foreign.resolve("SKILL.md")) shouldBe "---\nname: something-else\n---\n"
        Files.readString(home.resolve(".cursor/skills/kirc")) shouldBe "a file"
    }

    @Test
    fun `a symlink to another skill is never replaced`() {
        val other = Files.createDirectories(dir.resolve("other"))
        Files.writeString(other.resolve("SKILL.md"), "---\nname: other\n---\n")
        Files.createDirectories(home.resolve(".claude/skills"))
        Files.createSymbolicLink(home.resolve(".claude/skills/kirc"), other)

        val step = install(SkillMode.COPY, "claude").steps.single()

        step.action shouldBe SkillAction.SKIP
        step.note.shouldNotBeNull() shouldContain "symlink to another skill"
    }

    @Test
    fun `a copy with other files is not replaced by a link`() {
        run(install(SkillMode.COPY, "claude"))
        Files.writeString(home.resolve(".claude/skills/kirc/notes.md"), "mine")

        val step = install(SkillMode.SYMLINK, "claude").steps.last()

        step.action shouldBe SkillAction.SKIP
        step.failure.shouldBeTrue()
        // a copy update keeps the other files
        run(install(SkillMode.COPY, "claude", skill = newer))
        Files.readString(home.resolve(".claude/skills/kirc/notes.md")) shouldBe "mine"
    }

    @Test
    fun `project scope installs below the repository root with relative links`() {
        val plan = install(SkillMode.SYMLINK, "claude", "copilot", scope = SkillScope.PROJECT)
        val repo = dir.resolve("repo")
        plan.root shouldBe repo
        plan.steps.map { repo.relativize(it.path).toString() } shouldContainExactly
            listOf(".agents/skills/kirc", ".claude/skills/kirc", ".github/skills/kirc")

        run(plan)

        Files.readSymbolicLink(repo.resolve(".github/skills/kirc")) shouldBe Path.of("../../.agents/skills/kirc")
        Files.readString(repo.resolve(".github/skills/kirc/SKILL.md")) shouldBe content
    }

    @Test
    fun `uninstall removes links and copies of kirc only`() {
        run(install(SkillMode.SYMLINK, "claude", "cursor"))
        val foreign = Files.createDirectories(home.resolve(".gemini/skills/kirc"))
        Files.writeString(foreign.resolve("SKILL.md"), "---\nname: mine\n---\n")
        val otherSkill = Files.createDirectories(home.resolve(".claude/skills/other"))
        Files.writeString(otherSkill.resolve("SKILL.md"), "---\nname: other\n---\n")

        val plan = planUninstall(env(), SkillAgents.ALL, SkillScope.USER, content)
        // links go first
        plan.steps.first().kind shouldBe SkillEntryKind.LINK
        plan.steps.associate { home.relativize(it.path).toString() to it.action } shouldBe mapOf(
            ".claude/skills/kirc" to SkillAction.REMOVE,
            ".cursor/skills/kirc" to SkillAction.REMOVE,
            ".agents/skills/kirc" to SkillAction.REMOVE,
            ".gemini/skills/kirc" to SkillAction.SKIP,
            ".copilot/skills/kirc" to SkillAction.ABSENT,
            ".config/opencode/skills/kirc" to SkillAction.ABSENT,
        )
        plan.steps.none { it.failure }.shouldBeTrue()
        run(plan)

        Files.exists(home.resolve(".claude/skills/kirc")).shouldBeFalse()
        Files.exists(home.resolve(".agents/skills/kirc")).shouldBeFalse()
        Files.exists(foreign.resolve("SKILL.md")).shouldBeTrue()
        Files.exists(otherSkill.resolve("SKILL.md")).shouldBeTrue()
        planUninstall(env(), SkillAgents.ALL, SkillScope.USER, content).noChanges.shouldBeTrue()
    }

    @Test
    fun `uninstall keeps a shared copy that another agent still links to`() {
        run(install(SkillMode.SYMLINK, "claude", "cursor"))

        val plan = planUninstall(env(), agents("claude", "codex"), SkillScope.USER, content)
        plan.steps.associate { home.relativize(it.path).toString() to it.action } shouldBe mapOf(
            ".claude/skills/kirc" to SkillAction.REMOVE,
            ".agents/skills/kirc" to SkillAction.SKIP,
        )
        plan.steps.last().note.shouldNotBeNull() shouldContain "cursor"
        run(plan)

        skillAt(".cursor/skills/kirc") shouldBe content
    }

    @Test
    fun `uninstall keeps other files in a copy`() {
        run(install(SkillMode.COPY, "claude"))
        Files.writeString(home.resolve(".claude/skills/kirc/notes.md"), "mine")

        val plan = planUninstall(env(), agents("claude"), SkillScope.USER, content)
        plan.steps.single().note.shouldNotBeNull() shouldContain "other files"
        run(plan)

        Files.exists(home.resolve(".claude/skills/kirc/SKILL.md")).shouldBeFalse()
        Files.readString(home.resolve(".claude/skills/kirc/notes.md")) shouldBe "mine"
    }

    @Test
    fun `a step that fails is reported and the others still run`() {
        Files.createDirectories(home)
        // a file where the skills directory should be
        Files.writeString(home.resolve(".cursor"), "not a directory")

        val results = executePlan(install(SkillMode.COPY, "cursor", "claude"))

        results[0].failed.shouldBeTrue()
        results[0].error.shouldNotBeNull()
        results[1].failed.shouldBeFalse()
        skillAt(".claude/skills/kirc") shouldBe content
    }

    @Test
    fun `a dangling symlink to something not named kirc is another skill's`() {
        Files.createDirectories(home.resolve(".claude/skills"))
        Files.createSymbolicLink(home.resolve(".claude/skills/kirc"), Path.of("/mnt/unmounted/my-skill"))

        install(SkillMode.COPY, "claude").steps.single().action shouldBe SkillAction.SKIP
        planUninstall(env(), agents("claude"), SkillScope.USER, content).steps.single().action shouldBe SkillAction.SKIP
    }

    @Test
    fun `an unreadable SKILL md is another skill's`() {
        val entry = Files.createDirectories(home.resolve(".claude/skills/kirc"))
        Files.write(entry.resolve("SKILL.md"), byteArrayOf(0xC3.toByte(), 0x28))

        val step = install(SkillMode.COPY, "claude").steps.single()

        step.action shouldBe SkillAction.SKIP
        step.note.shouldNotBeNull() shouldContain "unreadable"
    }

    @Test
    fun `links behind a symlinked agent directory are recognized, also by uninstall`() {
        // dotfiles: ~/.claude is a symlink into another directory
        val dotfiles = Files.createDirectories(dir.resolve("dotfiles/claude"))
        Files.createDirectories(home)
        Files.createSymbolicLink(home.resolve(".claude"), dotfiles)
        run(install(SkillMode.SYMLINK, "claude"))

        skillAt(".claude/skills/kirc") shouldBe content
        install(SkillMode.SYMLINK, "claude").noChanges.shouldBeTrue()
        // removing only the shared copy keeps it, as Claude Code still links to it
        val plan = planUninstall(env(), agents("agents"), SkillScope.USER, content)
        plan.steps.single().action shouldBe SkillAction.SKIP
        plan.steps.single().note.shouldNotBeNull() shouldContain "claude"
    }

    @Test
    fun `no links are created to a shared entry of another skill`() {
        val foreign = Files.createDirectories(home.resolve(".agents/skills/kirc"))
        Files.writeString(foreign.resolve("SKILL.md"), "---\nname: mine\n---\n")

        val plan = install(SkillMode.SYMLINK, "claude", "cursor")
        plan.steps.map { it.action } shouldContainExactly listOf(SkillAction.SKIP, SkillAction.SKIP, SkillAction.SKIP)
        plan.steps.all { it.failure }.shouldBeTrue()
        executePlan(plan)

        Files.exists(home.resolve(".claude/skills/kirc"), LinkOption.NOFOLLOW_LINKS).shouldBeFalse()
    }

    @Test
    fun `no links are created when the shared copy cannot be written`() {
        Files.createDirectories(home)
        Files.writeString(home.resolve(".agents"), "a file where the directory should be")

        val results = executePlan(install(SkillMode.SYMLINK, "claude"))

        results.map { it.failed } shouldContainExactly listOf(true, true)
        results[1].error.shouldNotBeNull() shouldContain "shared copy"
        Files.exists(home.resolve(".claude/skills/kirc"), LinkOption.NOFOLLOW_LINKS).shouldBeFalse()
    }

    @Test
    fun `a shared entry that is a symlink becomes the copy the links point to`() {
        val checkout = Files.createDirectories(dir.resolve("checkout/kirc"))
        Files.writeString(checkout.resolve("SKILL.md"), content)
        Files.createDirectories(home.resolve(".agents/skills"))
        Files.createSymbolicLink(home.resolve(".agents/skills/kirc"), checkout)

        run(install(SkillMode.SYMLINK, "claude", skill = newer))

        Files.isSymbolicLink(home.resolve(".agents/skills/kirc")).shouldBeFalse()
        Files.readSymbolicLink(home.resolve(".claude/skills/kirc")) shouldBe Path.of("../../.agents/skills/kirc")
        Files.readString(checkout.resolve("SKILL.md")) shouldBe content
        install(SkillMode.SYMLINK, "claude", skill = newer).noChanges.shouldBeTrue()
    }

    @Test
    fun `realPath resolves the existing part of a path`() {
        val real = Files.createDirectories(dir.resolve("real"))
        Files.createSymbolicLink(dir.resolve("link"), real)

        realPath(dir.resolve("link/a/b")) shouldBe real.toRealPath().resolve("a/b")
    }
}
