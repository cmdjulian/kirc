package de.cmdjulian.kirc.cli.skill

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.name

/** How the skill is installed into an agent's skills directory. */
internal enum class SkillMode(val id: String) {
    /** A real copy of `SKILL.md` in each skills directory. */
    COPY("copy"),

    /** One real copy in the shared `.agents/skills`, and a relative symlink to it in each other skills directory. */
    SYMLINK("symlink"),
}

/** What a step does to a `<skills dir>/kirc` entry. */
internal enum class SkillAction(val id: String, val done: String) {
    /** Creates the entry. */
    CREATE("create", "created"),

    /** Replaces the entry: a different `SKILL.md`, a different link target, or a copy instead of a link. */
    UPDATE("update", "updated"),

    /** Leaves the entry as it is, as it is already what the step wants. */
    UNCHANGED("unchanged", "unchanged"),

    /** Removes the entry (uninstall). */
    REMOVE("remove", "removed"),

    /** Nothing to remove (uninstall). */
    ABSENT("absent", "absent"),

    /** Leaves the entry alone although asked to change it: another skill, other files, or still used (see the note). */
    SKIP("skip", "skipped"),
}

/** The form of a `<skills dir>/kirc` entry. */
internal enum class SkillEntryKind(val id: String) {
    COPY("copy"),
    LINK("symlink"),
}

/**
 * One change to the entry [path] (`<skills dir>/kirc`) for [agents].
 *
 * @property kind the form of the entry the step creates, keeps or removes
 * @property linkTarget the target of the symlink, relative to the parent of [path]
 * @property note why the step is a [SkillAction.SKIP], or what else it does
 * @property failure whether the step keeps the operation from succeeding (another skill in the way)
 */
internal data class SkillStep(
    val path: Path,
    val agents: List<String>,
    val action: SkillAction,
    val kind: SkillEntryKind,
    val linkTarget: Path? = null,
    val note: String? = null,
    val failure: Boolean = false,
)

/** The outcome of a [SkillStep]: [error] is the reason it failed, `null` if it succeeded. */
internal data class SkillStepResult(val step: SkillStep, val error: String? = null) {
    /** Whether the step failed, or was skipped because another skill is in the way. */
    val failed: Boolean get() = error != null || step.failure
}

/** Install or uninstall. */
internal enum class SkillOperation(val id: String) {
    INSTALL("install"),
    UNINSTALL("uninstall"),
}

/**
 * What `kirc skill install` or `uninstall` is going to do: a pure value, shown to the user and then executed.
 *
 * @property root the base directory of [scope]: the home directory or the project root
 * @property mode the install mode; `null` for an uninstall
 * @property content the `SKILL.md` a copy gets
 */
internal data class SkillPlan(
    val operation: SkillOperation,
    val scope: SkillScope,
    val mode: SkillMode?,
    val root: Path,
    val steps: List<SkillStep>,
    val content: String,
) {
    /** Whether executing the plan changes nothing. */
    val noChanges: Boolean get() = steps.none {
        it.action == SkillAction.CREATE || it.action == SkillAction.UPDATE || it.action == SkillAction.REMOVE
    }
}

/** What is at a `<skills dir>/kirc` path. */
internal sealed interface SkillEntry {
    data object Absent : SkillEntry

    /** A symlink to the kirc skill, or a dangling one to a directory named kirc; [resolved] is its real target. */
    data class Link(val target: Path, val resolved: Path) : SkillEntry

    /** A directory with the kirc skill's `SKILL.md`; [otherFiles] if it holds anything else. */
    data class Copy(val content: String, val otherFiles: Boolean) : SkillEntry

    /** Something that is not the kirc skill. */
    data class Foreign(val reason: String) : SkillEntry
}

/**
 * What is at [entry] (a `<skills dir>/kirc` path); it is kirc's if its `SKILL.md` is named kirc. A dangling symlink is
 * kirc's only if it points to a directory named kirc. Anything that cannot be read is [SkillEntry.Foreign].
 */
internal fun inspectEntry(entry: Path): SkillEntry = try {
    if (Files.isSymbolicLink(entry)) inspectLink(entry) else inspectDirectory(entry)
} catch (e: IOException) {
    SkillEntry.Foreign("unreadable (${e.message})")
}

private fun inspectLink(entry: Path): SkillEntry {
    val target = Files.readSymbolicLink(entry)
    // the OS resolves a relative target from the real parent directory, which differs when a parent is a symlink
    val resolved = realPath(realPath(entry.parent).resolve(target))
    if (!Files.exists(resolved)) {
        return if (resolved.fileName?.toString() == EmbeddedSkill.NAME) {
            SkillEntry.Link(target, resolved)
        } else {
            SkillEntry.Foreign("a dangling symlink to $target")
        }
    }
    val skill = resolved.resolve(EmbeddedSkill.FILE_NAME)
    val name = if (Files.isRegularFile(skill)) skillName(Files.readString(skill)) else null
    return if (name == EmbeddedSkill.NAME) SkillEntry.Link(target, resolved) else SkillEntry.Foreign("a symlink to another skill ($target)")
}

private fun inspectDirectory(entry: Path): SkillEntry {
    if (!Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) return SkillEntry.Absent
    if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) return SkillEntry.Foreign("a file, not a skill directory")
    val skill = entry.resolve(EmbeddedSkill.FILE_NAME)
    if (!Files.isRegularFile(skill, LinkOption.NOFOLLOW_LINKS)) return SkillEntry.Foreign("a directory without ${EmbeddedSkill.FILE_NAME}")
    val content = Files.readString(skill)
    if (skillName(content) != EmbeddedSkill.NAME) return SkillEntry.Foreign("a ${EmbeddedSkill.FILE_NAME} of another skill")
    val otherFiles = Files.list(entry).use { files -> files.anyMatch { it.name != EmbeddedSkill.FILE_NAME } }
    return SkillEntry.Copy(content, otherFiles)
}

/**
 * [path] with symlinks resolved, also when it does not exist yet: its nearest existing ancestor is resolved. Two
 * skills directories with the same real path (`~/.claude/skills` linked to `~/.agents/skills`) are one directory.
 */
internal fun realPath(path: Path): Path {
    val absolute = path.toAbsolutePath().normalize()
    var existing: Path? = absolute
    while (existing != null && !Files.exists(existing)) existing = existing.parent
    if (existing == null) return absolute
    val real = try {
        existing.toRealPath()
    } catch (_: IOException) {
        existing
    }
    return real.resolve(existing.relativize(absolute)).normalize()
}

/** The skills directories of [agents] in [scope], each once, with the agents that read it, in the order of [agents]. */
private fun skillsDirs(
    env: SkillEnvironment,
    agents: List<SkillAgent>,
    scope: SkillScope,
    projectRoot: Path,
): Map<Path, Pair<Path, List<String>>> {
    val dirs = LinkedHashMap<Path, Pair<Path, List<String>>>()
    for (agent in agents) {
        val dir = agent.skillsDir(env, scope, projectRoot).toAbsolutePath().normalize()
        val key = realPath(dir)
        val previous = dirs[key]
        dirs[key] = if (previous == null) dir to listOf(agent.id) else previous.first to previous.second + agent.id
    }
    return dirs
}

/**
 * The plan to install the skill [content] for [agents] in [scope] with [mode]. Entries that already hold the skill
 * are updated or left unchanged, so running it again changes nothing; an entry named kirc that is not the kirc skill is
 * never touched (a failed [SkillAction.SKIP]).
 *
 * With [SkillMode.SYMLINK] the real copy goes to the shared `.agents/skills/kirc` of the scope (also when no selected
 * agent reads that directory), and every other skills directory gets a relative symlink to it. If another skill holds
 * the shared entry, no link is created.
 */
internal fun planInstall(env: SkillEnvironment, agents: List<SkillAgent>, scope: SkillScope, mode: SkillMode, content: String): SkillPlan {
    val root = if (scope == SkillScope.USER) env.home else env.projectRoot()
    val dirs = skillsDirs(env, agents, scope, root)
    val steps = mutableListOf<SkillStep>()
    when (mode) {
        SkillMode.COPY -> dirs.values.forEach { (dir, ids) -> steps += copyStep(dir.resolve(EmbeddedSkill.NAME), ids, content) }

        SkillMode.SYMLINK -> {
            val sharedDir = SkillAgents.SHARED.skillsDir(env, scope, root).toAbsolutePath().normalize()
            val sharedKey = realPath(sharedDir)
            val sharedStep = copyStep(sharedDir.resolve(EmbeddedSkill.NAME), dirs[sharedKey]?.second.orEmpty(), content)
            steps += sharedStep
            // the real shared directory, not the entry: an entry that is a symlink itself becomes a copy
            val realShared = sharedKey.resolve(EmbeddedSkill.NAME)
            dirs.filterKeys { it != sharedKey }.values.forEach { (dir, ids) ->
                val entry = dir.resolve(EmbeddedSkill.NAME)
                steps += if (sharedStep.failure) {
                    SkillStep(entry, ids, SkillAction.SKIP, SkillEntryKind.LINK, note = "the shared copy is not kirc's", failure = true)
                } else {
                    // relative between the real directories, so the link also works when a parent is a symlink
                    linkStep(entry, ids, realPath(dir).relativize(realShared), realShared)
                }
            }
        }
    }
    return SkillPlan(SkillOperation.INSTALL, scope, mode, root, steps, content)
}

private fun copyStep(entry: Path, agents: List<String>, content: String): SkillStep {
    fun step(action: SkillAction, note: String? = null, failure: Boolean = false) =
        SkillStep(entry, agents, action, SkillEntryKind.COPY, note = note, failure = failure)
    return when (val existing = inspectEntry(entry)) {
        SkillEntry.Absent -> step(SkillAction.CREATE)
        is SkillEntry.Copy -> step(if (existing.content == content) SkillAction.UNCHANGED else SkillAction.UPDATE)
        is SkillEntry.Link -> step(SkillAction.UPDATE, "replaces the symlink to ${existing.target}")
        is SkillEntry.Foreign -> step(SkillAction.SKIP, "${entry.fileName} is ${existing.reason}", failure = true)
    }
}

private fun linkStep(entry: Path, agents: List<String>, target: Path, realTarget: Path): SkillStep {
    fun step(action: SkillAction, note: String? = null, failure: Boolean = false) =
        SkillStep(entry, agents, action, SkillEntryKind.LINK, target, note, failure)
    return when (val existing = inspectEntry(entry)) {
        SkillEntry.Absent -> step(SkillAction.CREATE)

        is SkillEntry.Link -> when {
            existing.target == target && existing.resolved == realTarget -> step(SkillAction.UNCHANGED)
            else -> step(SkillAction.UPDATE, "replaces the symlink to ${existing.target}")
        }

        is SkillEntry.Copy if existing.otherFiles -> step(SkillAction.SKIP, "the copy holds other files", failure = true)

        is SkillEntry.Copy -> step(SkillAction.UPDATE, "replaces the copy")

        is SkillEntry.Foreign -> step(SkillAction.SKIP, "${entry.fileName} is ${existing.reason}", failure = true)
    }
}

/**
 * The plan to remove the kirc skill from the skills directories of [agents] in [scope]. Only entries that are the kirc
 * skill are removed: a symlink (never its target), or the `SKILL.md` of a copy and then its directory if nothing else
 * is in it. A copy that a symlink of an agent not in [agents] still points to is kept.
 */
internal fun planUninstall(env: SkillEnvironment, agents: List<SkillAgent>, scope: SkillScope, content: String): SkillPlan {
    val root = if (scope == SkillScope.USER) env.home else env.projectRoot()
    val dirs = skillsDirs(env, agents, scope, root)
    val selected = dirs.keys
    // the copies that the kirc links of the other skills directories point to
    val stillLinked = skillsDirs(env, SkillAgents.ALL, scope, root)
        .filterKeys { it !in selected }
        .values
        .mapNotNull { (dir, ids) ->
            (inspectEntry(dir.resolve(EmbeddedSkill.NAME)) as? SkillEntry.Link)?.let { it.resolved to ids }
        }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, ids) -> ids.flatten() }
    val steps = dirs.values.map { (dir, ids) ->
        val entry = dir.resolve(EmbeddedSkill.NAME)
        when (val existing = inspectEntry(entry)) {
            SkillEntry.Absent -> SkillStep(entry, ids, SkillAction.ABSENT, SkillEntryKind.COPY)

            is SkillEntry.Link -> SkillStep(entry, ids, SkillAction.REMOVE, SkillEntryKind.LINK, existing.target)

            is SkillEntry.Copy -> {
                val users = stillLinked[realPath(entry)]
                when {
                    users != null -> SkillStep(
                        entry,
                        ids,
                        SkillAction.SKIP,
                        SkillEntryKind.COPY,
                        note = "still linked by ${users.joinToString()}",
                    )

                    existing.otherFiles -> SkillStep(entry, ids, SkillAction.REMOVE, SkillEntryKind.COPY, note = "keeps the other files")

                    else -> SkillStep(entry, ids, SkillAction.REMOVE, SkillEntryKind.COPY)
                }
            }

            is SkillEntry.Foreign -> SkillStep(
                entry,
                ids,
                SkillAction.SKIP,
                SkillEntryKind.COPY,
                note = "${entry.fileName} is ${existing.reason}",
            )
        }
    }
    // links first, so no link points to a removed copy in between
    return SkillPlan(SkillOperation.UNINSTALL, scope, null, root, steps.sortedBy { it.kind != SkillEntryKind.LINK }, content)
}
