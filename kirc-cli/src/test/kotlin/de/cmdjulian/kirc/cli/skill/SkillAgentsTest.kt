package de.cmdjulian.kirc.cli.skill

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class SkillAgentsTest {
    @TempDir
    lateinit var dir: Path

    private val home: Path get() = dir.resolve("home")
    private val bin: Path get() = dir.resolve("bin")

    private fun env(vararg vars: Pair<String, String>, windows: Boolean = false): SkillEnvironment {
        Files.createDirectories(home)
        Files.createDirectories(bin)
        return SkillEnvironment(home, dir.resolve("work"), mapOf("PATH" to bin.toString()) + vars, windows)
    }

    private fun executable(name: String): Path {
        val file = Files.createDirectories(bin).resolve(name)
        Files.writeString(file, "#!/bin/sh\n")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
        return file
    }

    private fun detected(env: SkillEnvironment): List<String> = detectAgents(env).filter { it.detected }.map { it.agent.id }

    @Test
    fun `nothing is detected on an empty machine`() {
        detected(env()).shouldContainExactly()
    }

    @Test
    fun `an agent is detected by its config directory or its binary on PATH`() {
        val env = env()
        Files.createDirectories(home.resolve(".claude"))
        Files.createDirectories(home.resolve(".agents"))
        executable("gemini")
        executable("cursor-agent")

        detected(env) shouldContainExactly listOf("claude", "cursor", "gemini", "agents")
        val claude = detectAgents(env).first { it.agent.id == "claude" }
        claude.configDir shouldBe home.resolve(".claude")
        claude.binary.shouldBeNull()
        detectAgents(env).first { it.agent.id == "gemini" }.binary shouldBe bin.resolve("gemini")
    }

    @Test
    fun `a file on PATH that is not executable does not count`() {
        val env = env()
        Files.writeString(bin.resolve("codex"), "")

        detected(env).shouldContainExactly()
    }

    @Test
    fun `Windows finds the binary with a PATHEXT extension`() {
        val env = env("PATHEXT" to ".EXE;.CMD", windows = true)
        Files.writeString(bin.resolve("copilot.CMD"), "")

        env.onPath("copilot") shouldBe bin.resolve("copilot.CMD")
        detected(env) shouldContainExactly listOf("copilot")
    }

    @Test
    fun `no PATH finds no binary`() {
        SkillEnvironment(home, dir, emptyMap()).onPath("claude").shouldBeNull()
    }

    @Test
    fun `the default user skills directories`() {
        val env = env()

        SkillAgents.ALL.associate { it.id to home.relativize(it.userSkillsDir(env)).toString() } shouldBe mapOf(
            "claude" to ".claude/skills",
            "codex" to ".agents/skills",
            "cursor" to ".cursor/skills",
            "gemini" to ".gemini/skills",
            "copilot" to ".copilot/skills",
            "opencode" to ".config/opencode/skills",
            "agents" to ".agents/skills",
        )
        SkillAgents.ALL.associate { it.id to it.projectSkillsDir } shouldBe mapOf(
            "claude" to ".claude/skills",
            "codex" to ".agents/skills",
            "cursor" to ".cursor/skills",
            "gemini" to ".gemini/skills",
            "copilot" to ".github/skills",
            "opencode" to ".opencode/skills",
            "agents" to ".agents/skills",
        )
    }

    @Test
    fun `environment overrides move the config and skills directories`() {
        val env = env(
            "CLAUDE_CONFIG_DIR" to dir.resolve("claude-work").toString(),
            "CODEX_HOME" to dir.resolve("codex").toString(),
            "GEMINI_CLI_HOME" to dir.resolve("gemini-home").toString(),
            "COPILOT_HOME" to dir.resolve("copilot").toString(),
            "XDG_CONFIG_HOME" to dir.resolve("xdg").toString(),
        )
        Files.createDirectories(dir.resolve("codex"))

        SkillAgents.byId("claude")!!.userSkillsDir(env) shouldBe dir.resolve("claude-work/skills")
        SkillAgents.byId("gemini")!!.userSkillsDir(env) shouldBe dir.resolve("gemini-home/.gemini/skills")
        SkillAgents.byId("copilot")!!.userSkillsDir(env) shouldBe dir.resolve("copilot/skills")
        SkillAgents.byId("opencode")!!.userSkillsDir(env) shouldBe dir.resolve("xdg/opencode/skills")
        // Codex reads ~/.agents/skills; CODEX_HOME only shows that it is installed
        SkillAgents.byId("codex")!!.userSkillsDir(env) shouldBe home.resolve(".agents/skills")
        detected(env) shouldContainExactly listOf("codex")
    }

    @Test
    fun `a blank override is ignored and a relative one starts at the working directory`() {
        val env = env("CLAUDE_CONFIG_DIR" to " ", "COPILOT_HOME" to "rel")

        SkillAgents.byId("claude")!!.userSkillsDir(env) shouldBe home.resolve(".claude/skills")
        SkillAgents.byId("copilot")!!.userSkillsDir(env) shouldBe dir.resolve("work/rel/skills")
    }

    @Test
    fun `byId ignores case and knows no other agent`() {
        SkillAgents.byId("Claude")?.id shouldBe "claude"
        SkillAgents.byId("vim").shouldBeNull()
    }

    @Test
    fun `the project root is the nearest directory with a git repository`() {
        val repo = Files.createDirectories(dir.resolve("repo"))
        Files.createDirectories(repo.resolve(".git"))
        val nested = Files.createDirectories(repo.resolve("a/b"))

        SkillEnvironment(home, nested, emptyMap()).projectRoot() shouldBe repo
        val outside = Files.createDirectories(dir.resolve("plain"))
        SkillEnvironment(home, outside, emptyMap()).projectRoot() shouldBe outside
    }

    @Test
    fun `the home directory is HOME, or USERPROFILE on Windows, like the agents use it`() {
        SkillEnvironment.homeDir(mapOf("HOME" to "/h"), windows = false, userHome = "/u") shouldBe Path.of("/h")
        SkillEnvironment.homeDir(mapOf("HOME" to ""), windows = false, userHome = "/u") shouldBe Path.of("/u")
        SkillEnvironment.homeDir(mapOf("HOME" to "/h", "USERPROFILE" to "/p"), windows = true, userHome = "/u") shouldBe Path.of("/p")
        SkillEnvironment.homeDir(emptyMap(), windows = true, userHome = "/u") shouldBe Path.of("/u")
        SkillEnvironment.system().workingDir.isAbsolute shouldBe true
    }
}
