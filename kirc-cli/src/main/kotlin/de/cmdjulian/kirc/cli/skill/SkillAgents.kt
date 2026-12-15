package de.cmdjulian.kirc.cli.skill

import java.nio.file.Files
import java.nio.file.Path

/**
 * A coding agent that loads Agent Skills (`<skills dir>/<name>/SKILL.md`).
 *
 * @property id the identifier of `--agent`
 * @property displayName the name shown to the user
 * @property configDir the agent's own directory; it exists once the agent ran on this machine
 * @property binaries the executables that show the agent is installed
 * @property userSkillsDir the skills directory that applies to all projects
 * @property projectSkillsDir the skills directory of a project, relative to its root
 */
internal data class SkillAgent(
    val id: String,
    val displayName: String,
    val configDir: (SkillEnvironment) -> Path,
    val binaries: List<String>,
    val userSkillsDir: (SkillEnvironment) -> Path,
    val projectSkillsDir: String,
) {
    /** The skills directory of [scope]; [projectRoot] is the base of the project scope. */
    fun skillsDir(env: SkillEnvironment, scope: SkillScope, projectRoot: Path): Path = when (scope) {
        SkillScope.USER -> userSkillsDir(env)
        SkillScope.PROJECT -> projectRoot.resolve(projectSkillsDir)
    }
}

/** Where a skill is installed: for all projects of the user, or for one project. */
internal enum class SkillScope(val id: String) {
    USER("user"),
    PROJECT("project"),
}

/**
 * The agents `kirc skill` knows, from their documentation (December 2026). Adding an agent is one entry.
 *
 * - Claude Code: `~/.claude/skills` (`$CLAUDE_CONFIG_DIR` relocates `~/.claude`), `.claude/skills`
 * - OpenAI Codex: `~/.agents/skills` and `.agents/skills` (its old `~/.codex/skills` is no longer documented);
 *   `$CODEX_HOME` (default `~/.codex`) only for detection
 * - Cursor: `~/.cursor/skills`, `.cursor/skills`
 * - Gemini CLI: `~/.gemini/skills` (`$GEMINI_CLI_HOME` replaces the home that holds `.gemini`), `.gemini/skills`
 * - GitHub Copilot: `~/.copilot/skills` (`$COPILOT_HOME` relocates `~/.copilot`), `.github/skills`
 * - OpenCode: `~/.config/opencode/skills` (`$XDG_CONFIG_HOME` replaces `~/.config`), `.opencode/skills`
 * - the shared Agent Skills directory `~/.agents/skills` / `.agents/skills`, which Codex, Cursor, Gemini CLI, Copilot
 *   and OpenCode all read; symlink mode keeps the one real copy there
 */
internal object SkillAgents {
    private fun claudeDir(env: SkillEnvironment): Path = env.dirOf("CLAUDE_CONFIG_DIR") ?: env.home.resolve(".claude")

    private fun geminiDir(env: SkillEnvironment): Path = (env.dirOf("GEMINI_CLI_HOME") ?: env.home).resolve(".gemini")

    private fun copilotDir(env: SkillEnvironment): Path = env.dirOf("COPILOT_HOME") ?: env.home.resolve(".copilot")

    private fun openCodeDir(env: SkillEnvironment): Path = (env.dirOf("XDG_CONFIG_HOME") ?: env.home.resolve(".config")).resolve("opencode")

    private fun sharedDir(env: SkillEnvironment): Path = env.home.resolve(".agents")

    /** The shared `.agents/skills` directory of the Agent Skills convention. */
    val SHARED: SkillAgent =
        SkillAgent("agents", "Shared .agents/skills", ::sharedDir, emptyList(), { sharedDir(it).resolve("skills") }, ".agents/skills")

    val ALL: List<SkillAgent> = listOf(
        SkillAgent("claude", "Claude Code", ::claudeDir, listOf("claude"), { claudeDir(it).resolve("skills") }, ".claude/skills"),
        SkillAgent(
            "codex",
            "OpenAI Codex",
            { it.dirOf("CODEX_HOME") ?: it.home.resolve(".codex") },
            listOf("codex"),
            { sharedDir(it).resolve("skills") },
            ".agents/skills",
        ),
        SkillAgent(
            "cursor",
            "Cursor",
            { it.home.resolve(".cursor") },
            listOf("cursor", "cursor-agent"),
            { it.home.resolve(".cursor/skills") },
            ".cursor/skills",
        ),
        SkillAgent("gemini", "Gemini CLI", ::geminiDir, listOf("gemini"), { geminiDir(it).resolve("skills") }, ".gemini/skills"),
        SkillAgent("copilot", "GitHub Copilot", ::copilotDir, listOf("copilot"), { copilotDir(it).resolve("skills") }, ".github/skills"),
        SkillAgent("opencode", "OpenCode", ::openCodeDir, listOf("opencode"), { openCodeDir(it).resolve("skills") }, ".opencode/skills"),
        SHARED,
    )

    /** The agent with [id], or `null` if there is none. */
    fun byId(id: String): SkillAgent? = ALL.firstOrNull { it.id == id.lowercase() }
}

/**
 * The result of looking for [agent] on this machine.
 *
 * @property configDir the agent's directory if it exists
 * @property binary the agent's executable on `PATH` if there is one
 */
internal data class DetectedAgent(val agent: SkillAgent, val configDir: Path?, val binary: Path?) {
    val detected: Boolean get() = configDir != null || binary != null
}

/** Looks for each of [agents]: its directory, or one of its executables on `PATH`. */
internal fun detectAgents(env: SkillEnvironment, agents: List<SkillAgent> = SkillAgents.ALL): List<DetectedAgent> = agents.map { agent ->
    DetectedAgent(
        agent = agent,
        configDir = agent.configDir(env).takeIf { Files.isDirectory(it) },
        binary = agent.binaries.firstNotNullOfOrNull(env::onPath),
    )
}
