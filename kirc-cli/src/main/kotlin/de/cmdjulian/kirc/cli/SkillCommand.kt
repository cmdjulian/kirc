package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.mordant.terminal.Terminal
import de.cmdjulian.kirc.cli.skill.DetectedAgent
import de.cmdjulian.kirc.cli.skill.EmbeddedSkill
import de.cmdjulian.kirc.cli.skill.SkillAction
import de.cmdjulian.kirc.cli.skill.SkillAgent
import de.cmdjulian.kirc.cli.skill.SkillAgents
import de.cmdjulian.kirc.cli.skill.SkillEntryKind
import de.cmdjulian.kirc.cli.skill.SkillEnvironment
import de.cmdjulian.kirc.cli.skill.SkillMode
import de.cmdjulian.kirc.cli.skill.SkillOperation
import de.cmdjulian.kirc.cli.skill.SkillPlan
import de.cmdjulian.kirc.cli.skill.SkillScope
import de.cmdjulian.kirc.cli.skill.SkillStep
import de.cmdjulian.kirc.cli.skill.SkillStepResult
import de.cmdjulian.kirc.cli.skill.detectAgents
import de.cmdjulian.kirc.cli.skill.executePlan
import de.cmdjulian.kirc.cli.skill.planInstall
import de.cmdjulian.kirc.cli.skill.planUninstall
import kotlinx.serialization.Serializable
import java.nio.file.Path

/**
 * `kirc skill`: the agent skill built into the CLI. The detection, the plans and their execution live in
 * [de.cmdjulian.kirc.cli.skill]; these commands parse, prompt and render.
 *
 * @param env the machine to install on (replaceable in tests)
 * @param io the terminal prompts and the output (replaceable in tests)
 * @param version the CLI version the skill is stamped with
 */
internal class SkillCommand(
    env: () -> SkillEnvironment = SkillEnvironment::system,
    io: SkillIo = SkillIo.Default,
    version: () -> String = { CliVersion.VERSION },
) : CoreSuspendingCliktCommand(name = "skill") {
    init {
        subcommands(
            SkillShowCommand(io, version),
            SkillInstallCommand(env, io, version),
            SkillUninstallCommand(env, io, version),
        )
    }

    override fun help(context: Context): String =
        "Install the kirc agent skill (SKILL.md) for coding agents such as Claude Code, Codex, Cursor, Gemini CLI, " +
            "GitHub Copilot and OpenCode."

    override suspend fun run() = Unit
}

/** Terminal prompts and output of `kirc skill`. */
internal interface SkillIo {
    /** Whether the user can answer prompts: stdin and stdout are a terminal. */
    fun interactive(): Boolean

    /** Asks for a line on the terminal, `null` at the end of input. */
    fun prompt(text: String): String?

    fun out(text: String) = println(text)

    /**
     * Lets the user pick one or ([multiple]) several of [options] with the keyboard, [initial] preselected, and returns
     * the chosen indices; `null` when the terminal cannot switch to raw mode, then the caller asks with [prompt].
     * Cancelling (Esc, Ctrl+C) throws, nothing is changed.
     */
    fun select(title: String, options: List<SelectOption>, initial: Set<Int>, multiple: Boolean): Set<Int>? = null

    object Default : SkillIo {
        override fun interactive(): Boolean = System.console()?.isTerminal == true

        override fun prompt(text: String): String? = System.console()?.readLine("%s", text)

        override fun select(title: String, options: List<SelectOption>, initial: Set<Int>, multiple: Boolean): Set<Int>? {
            if (!interactive()) return null
            val chosen = runSelectMenuOnTerminal(Terminal(), title, SelectMenu(options, initial, multiple), System.out) ?: return null
            return chosen.ifEmpty { throw CliExecutionError("aborted, nothing was changed") }
        }
    }
}

private val AGENT_IDS: List<String> = SkillAgents.ALL.map { it.id }

private val AGENT_CHOICES: Map<String, String> = AGENT_IDS.associateWith { it }

private class SkillShowCommand(private val io: SkillIo, private val version: () -> String) : CoreSuspendingCliktCommand(name = "show") {
    override fun help(context: Context): String = "Print the agent skill (SKILL.md) of this kirc version to stdout."

    override suspend fun run() {
        io.out(EmbeddedSkill.render(version()).trimEnd('\n'))
    }
}

private class SkillInstallCommand(private val env: () -> SkillEnvironment, private val io: SkillIo, private val version: () -> String) :
    CoreSuspendingCliktCommand(name = "install") {
    private val agentIds: List<String> by option("--agent", help = "Install for this agent (repeatable)").choice(AGENT_CHOICES).multiple()
    private val allDetected: Boolean by option("--all-detected", help = "Install for every agent detected on this machine").flag()
    private val scope: SkillScope? by option(
        "--scope",
        help = "user: all projects (default); project: the repository of the current directory",
    )
        .choice(SkillScope.entries.associateBy { it.id })
    private val mode: SkillMode? by option(
        "--mode",
        help = "symlink: one shared copy in .agents/skills, linked from each agent (default, copy on Windows); copy: a copy per agent",
    ).choice(SkillMode.entries.associateBy { it.id })
    private val yes: Boolean by option("-y", "--yes", help = "Do not ask for confirmation").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print the plan without changing any file").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress informational output").flag()

    override fun help(context: Context): String =
        "Install the kirc agent skill for the coding agents on this machine. Without --agent/--all-detected it shows the " +
            "detected agents and asks which, where (user or project) and how (copy or symlink). Running it again updates " +
            "the kirc skill and never touches other skills."

    override suspend fun run() {
        val global = globalConfig()
        val isJson = json || global.json
        val effectiveQuiet = quiet || global.quiet || isJson
        val canPrompt = !global.noInput && !isJson && io.interactive()
        val environment = env()
        val detected = detectAgents(environment)

        if (canPrompt && agentIds.isEmpty() && !allDetected) io.out(renderDetection(detected))
        val chosenScope = scope ?: if (canPrompt) promptScope() else SkillScope.USER
        val agents = selectAgents(environment, detected, chosenScope, canPrompt)
        val chosenMode = mode ?: if (canPrompt) promptMode(environment) else defaultMode(environment)
        val plan = planInstall(environment, agents, chosenScope, chosenMode, EmbeddedSkill.render(version()))

        if (!isJson && (!effectiveQuiet || dryRun)) io.out(renderPlan(plan, environment, dryRun))
        if (dryRun) {
            if (isJson) io.out(encode(plan, detected, null, dryRun = true))
            return
        }
        if (canPrompt && needsConfirmation(plan) && !confirm()) throw CliExecutionError("aborted, nothing was changed")
        val results = executePlan(plan)
        if (isJson) {
            io.out(encode(plan, detected, results, dryRun = false))
        } else if (!effectiveQuiet) {
            io.out(renderSummary(plan, results))
        }
        failure(results, environment)?.let { throw it }
    }

    private fun selectAgents(
        env: SkillEnvironment,
        detected: List<DetectedAgent>,
        scope: SkillScope,
        canPrompt: Boolean,
    ): List<SkillAgent> {
        val found = detected.filter { it.detected }.map { it.agent }
        val chosen = agentIds.mapNotNull(SkillAgents::byId) + if (allDetected) found else emptyList()
        if (chosen.isNotEmpty()) return chosen.distinct()
        if (allDetected) throw CliExecutionError("no coding agent detected; choose one with --agent (${AGENT_IDS.joinToString()})")
        if (!canPrompt) {
            throw UsageError(
                "choose the agents with --agent <id> (${AGENT_IDS.joinToString()}) or --all-detected" +
                    if (found.isEmpty()) "" else " (detected: ${found.joinToString { it.id }})",
            )
        }
        return promptAgents(env, detected, scope)
    }

    private fun promptAgents(env: SkillEnvironment, detected: List<DetectedAgent>, scope: SkillScope): List<SkillAgent> {
        val root = if (scope == SkillScope.USER) env.home else env.projectRoot()
        val defaults = detected.filter { it.detected }.map { it.agent }.ifEmpty { listOf(SkillAgents.SHARED) }
        val options = detected.map { SelectOption(it.agent.displayName, displayPath(it.agent.skillsDir(env, scope, root), env)) }
        val initial = detected.indices.filterTo(mutableSetOf()) { detected[it].agent in defaults }
        io.select("Install for which agents?", options, initial, multiple = true)?.let { chosen ->
            return chosen.map { detected[it].agent }
        }
        io.out("Agents:")
        detected.forEachIndexed { index, entry ->
            val mark = if (entry.agent in defaults) "x" else " "
            val dir = displayPath(entry.agent.skillsDir(env, scope, root), env)
            io.out("  ${index + 1}) [$mark] ${entry.agent.displayName.padEnd(AGENT_NAME_WIDTH)} $dir")
        }
        val defaultText = defaults.joinToString(",") { (detected.indexOfFirst { d -> d.agent == it } + 1).toString() }
        return ask("Install for which agents? Numbers or ids, comma-separated, or 'all' [$defaultText]: ") { answer ->
            if (answer.isEmpty()) defaults else parseAgents(answer, detected.map { it.agent })
        }
    }

    private fun promptScope(): SkillScope {
        val options = listOf(SelectOption("user", "all projects"), SelectOption("project", "this project"))
        io.select("Install where?", options, setOf(0), multiple = false)?.let {
            return listOf(SkillScope.USER, SkillScope.PROJECT)[it.single()]
        }
        return askScope()
    }

    private fun askScope(): SkillScope = ask("Install for all projects (user) or this project (project)? [user]: ") { answer ->
        when (answer.lowercase()) {
            "", "u", "user" -> SkillScope.USER
            "p", "project" -> SkillScope.PROJECT
            else -> null
        }
    }

    private fun promptMode(env: SkillEnvironment): SkillMode {
        val default = defaultMode(env)
        val modes = listOf(SkillMode.SYMLINK, SkillMode.COPY)
        val options = listOf(
            SelectOption("symlink", "one shared copy in .agents/skills, linked from each agent"),
            SelectOption("copy", "a copy of the skill per agent"),
        )
        io.select("Install how?", options, setOf(modes.indexOf(default)), multiple = false)?.let { return modes[it.single()] }
        return ask("Symlink each agent to one shared copy (symlink), or copy the skill per agent (copy)? [${default.id}]: ") { answer ->
            when (answer.lowercase()) {
                "" -> default
                "s", "symlink", "link" -> SkillMode.SYMLINK
                "c", "copy" -> SkillMode.COPY
                else -> null
            }
        }
    }

    private fun needsConfirmation(plan: SkillPlan): Boolean = !yes && !plan.noChanges

    private fun confirm(): Boolean = ask("Proceed? [Y/n]: ") { answer ->
        when (answer.lowercase()) {
            "", "y", "yes" -> true
            "n", "no" -> false
            else -> null
        }
    }

    /** Asks [question] until [parse] accepts the answer (`null` rejects it), at most three times. */
    private fun <T : Any> ask(question: String, parse: (String) -> T?): T {
        repeat(MAX_PROMPTS) {
            val answer = io.prompt(question) ?: throw CliExecutionError("no answer, nothing was changed")
            parse(answer.trim())?.let { parsed -> return parsed }
            io.out("Invalid answer: ${answer.trim()}")
        }
        throw CliExecutionError("no valid answer, nothing was changed")
    }

    private companion object {
        const val MAX_PROMPTS = 3
        const val AGENT_NAME_WIDTH = 22
    }
}

private class SkillUninstallCommand(private val env: () -> SkillEnvironment, private val io: SkillIo, private val version: () -> String) :
    CoreSuspendingCliktCommand(name = "uninstall") {
    private val agentIds: List<String> by option("--agent", help = "Remove only for this agent (repeatable; default: all)")
        .choice(AGENT_CHOICES)
        .multiple()
    private val scope: SkillScope by option("--scope", help = "user (default) or project")
        .choice(SkillScope.entries.associateBy { it.id })
        .default(SkillScope.USER)
    private val yes: Boolean by option("-y", "--yes", help = "Do not ask for confirmation").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print the plan without changing any file").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress informational output").flag()

    override fun help(context: Context): String =
        "Remove the kirc agent skill that 'kirc skill install' installed. Other skills, and other files in the skill " +
            "directory, are never removed."

    override suspend fun run() {
        val global = globalConfig()
        val isJson = json || global.json
        val effectiveQuiet = quiet || global.quiet || isJson
        val canPrompt = !global.noInput && !isJson && io.interactive()
        val environment = env()
        val agents = agentIds.mapNotNull(SkillAgents::byId).distinct().ifEmpty { SkillAgents.ALL }
        val plan = planUninstall(environment, agents, scope, EmbeddedSkill.render(version()))

        if (!isJson && (!effectiveQuiet || dryRun)) io.out(renderPlan(plan, environment, dryRun))
        if (dryRun) {
            if (isJson) io.out(encode(plan, emptyList(), null, dryRun = true))
            return
        }
        if (canPrompt && !yes && !plan.noChanges) {
            val answer = io.prompt("Proceed? [Y/n]: ")?.trim()?.lowercase()
            if (answer !in setOf("", "y", "yes")) throw CliExecutionError("aborted, nothing was changed")
        }
        val results = executePlan(plan)
        if (isJson) {
            io.out(encode(plan, emptyList(), results, dryRun = false))
        } else if (!effectiveQuiet) {
            io.out(renderSummary(plan, results))
        }
        failure(results, environment)?.let { throw it }
    }
}

/** symlink, except on Windows, where creating one needs developer mode or admin rights. */
private fun defaultMode(env: SkillEnvironment): SkillMode = if (env.windows) SkillMode.COPY else SkillMode.SYMLINK

/** The agents of [answer] (numbers of [agents], ids, or `all`), or `null` if a part names none. */
internal fun parseAgents(answer: String, agents: List<SkillAgent>): List<SkillAgent>? {
    if (answer.equals("all", ignoreCase = true)) return agents
    val parts = answer.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
    val chosen =
        parts.map { part -> part.toIntOrNull()?.let { agents.getOrNull(it - 1) } ?: agents.firstOrNull { it.id == part.lowercase() } }
    return if (chosen.isEmpty() || chosen.any { it == null }) null else chosen.filterNotNull().distinct()
}

/** [path] with the home directory shown as `~`. */
internal fun displayPath(path: Path, env: SkillEnvironment): String {
    val home = env.home.toAbsolutePath().normalize()
    val absolute = path.toAbsolutePath().normalize()
    return if (absolute.startsWith(home) &&
        absolute != home
    ) {
        "~/" + home.relativize(absolute).toString().replace('\\', '/')
    } else {
        absolute.toString()
    }
}

internal fun renderDetection(detected: List<DetectedAgent>): String = buildString {
    append("Detected coding agents:")
    val found = detected.filter { it.detected }
    if (found.isEmpty()) append(" none")
    for (agent in found) {
        val evidence = listOfNotNull(agent.configDir?.let { "${it.fileName}" }, agent.binary?.let { "${it.fileName} on PATH" })
        append("\n  ${agent.agent.displayName} (${agent.agent.id}): ${evidence.joinToString()}")
    }
}

private fun stepLine(step: SkillStep, env: SkillEnvironment, action: String): String {
    val target = if (step.kind == SkillEntryKind.LINK &&
        step.linkTarget != null
    ) {
        " -> ${step.linkTarget.toString().replace('\\', '/')}"
    } else {
        ""
    }
    val who = step.agents.ifEmpty { listOf("shared copy") }.joinToString()
    val note = step.note?.let { ", $it" }.orEmpty()
    return "  ${action.padEnd(ACTION_WIDTH)} ${displayPath(step.path, env)}$target  ($who$note)"
}

private const val ACTION_WIDTH = 9

internal fun renderPlan(plan: SkillPlan, env: SkillEnvironment, dryRun: Boolean): String = buildString {
    val mode = plan.mode?.let { ", ${it.id}" }.orEmpty()
    append(if (dryRun) "Dry run, nothing is changed. " else "")
    append("Plan (${plan.operation.id}, ${plan.scope.id} scope$mode):")
    plan.steps.forEach { append("\n").append(stepLine(it, env, it.action.id)) }
}

internal fun renderSummary(plan: SkillPlan, results: List<SkillStepResult>): String {
    val counts = results.filter { it.error == null }.groupingBy { it.step.action }.eachCount()
    val parts = SkillAction.entries.mapNotNull { action -> counts[action]?.let { "$it ${action.done}" } }
    val what = if (plan.operation == SkillOperation.INSTALL) "Installed the kirc skill" else "Removed the kirc skill"
    return if (plan.noChanges) "The kirc skill is up to date: ${parts.joinToString()}" else "$what: ${parts.joinToString()}"
}

/** The error of the failed [results], or `null` if all succeeded. */
private fun failure(results: List<SkillStepResult>, env: SkillEnvironment): CliExecutionError? {
    val failed = results.filter { it.failed }
    if (failed.isEmpty()) return null
    return CliExecutionError(
        "these skill directories were not changed:\n" +
            failed.joinToString("\n") { "  ${displayPath(it.step.path, env)}: ${it.error ?: it.step.note}" },
    )
}

@Serializable
internal data class SkillAgentOutput(val id: String, val name: String, val detected: Boolean, val configDir: String?, val binary: String?)

@Serializable
internal data class SkillStepOutput(
    val path: String,
    val agents: List<String>,
    val action: String,
    val kind: String,
    val target: String? = null,
    val note: String? = null,
    val error: String? = null,
)

@Serializable
internal data class SkillOutput(
    val operation: String,
    val scope: String,
    val mode: String?,
    val root: String,
    val dryRun: Boolean,
    val ok: Boolean,
    val detectedAgents: List<SkillAgentOutput>,
    val steps: List<SkillStepOutput>,
)

private fun encode(plan: SkillPlan, detected: List<DetectedAgent>, results: List<SkillStepResult>?, dryRun: Boolean): String {
    val errors = results?.associate { it.step to it.error }.orEmpty()
    val output = SkillOutput(
        operation = plan.operation.id,
        scope = plan.scope.id,
        mode = plan.mode?.id,
        root = plan.root.toString(),
        dryRun = dryRun,
        ok = results?.none { it.failed } ?: plan.steps.none { it.failure },
        detectedAgents = detected.map {
            SkillAgentOutput(it.agent.id, it.agent.displayName, it.detected, it.configDir?.toString(), it.binary?.toString())
        },
        steps = plan.steps.map { step ->
            SkillStepOutput(
                path = step.path.toString(),
                agents = step.agents,
                action = step.action.id,
                kind = step.kind.id,
                target = step.linkTarget?.toString(),
                note = step.note,
                error = errors[step],
            )
        },
    )
    return CliJson.encodeToString(SkillOutput.serializer(), output)
}
