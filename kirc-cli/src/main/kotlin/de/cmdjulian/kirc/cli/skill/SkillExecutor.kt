package de.cmdjulian.kirc.cli.skill

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Executes [plan] step by step. A failing step does not stop the others; its result carries the error. Steps that
 * change nothing ([SkillAction.UNCHANGED], [SkillAction.ABSENT], [SkillAction.SKIP]) are only reported.
 */
internal fun executePlan(plan: SkillPlan): List<SkillStepResult> {
    var sharedCopyFailed = false
    return plan.steps.map { step ->
        // in symlink mode the shared copy comes first; without it a link would point to nothing
        if (sharedCopyFailed && step.kind == SkillEntryKind.LINK && step.action != SkillAction.REMOVE) {
            SkillStepResult(step, "not linked, the shared copy could not be written")
        } else {
            executeStep(plan, step).also { result ->
                if (plan.mode == SkillMode.SYMLINK && step === plan.steps.first() && result.error != null) sharedCopyFailed = true
            }
        }
    }
}

private fun executeStep(plan: SkillPlan, step: SkillStep): SkillStepResult = try {
    when (step.action) {
        SkillAction.CREATE, SkillAction.UPDATE -> when (step.kind) {
            SkillEntryKind.COPY -> writeCopy(step.path, plan.content)
            SkillEntryKind.LINK -> writeLink(step.path, checkNotNull(step.linkTarget) { "a link step without target" })
        }

        SkillAction.REMOVE -> remove(step.path)

        SkillAction.UNCHANGED, SkillAction.ABSENT, SkillAction.SKIP -> Unit
    }
    SkillStepResult(step)
} catch (e: IOException) {
    val hint = if (step.kind == SkillEntryKind.LINK &&
        step.action != SkillAction.REMOVE
    ) {
        " (where symlinks are not allowed, use --mode copy)"
    } else {
        ""
    }
    SkillStepResult(step, e.toString().removePrefix("java.nio.file.") + hint)
} catch (e: UnsupportedOperationException) {
    SkillStepResult(step, "symlinks are not supported here (${e.message}); use --mode copy")
}

/** Writes [content] to `entry/SKILL.md`, replacing a symlink at [entry]; the file is replaced atomically. */
private fun writeCopy(entry: Path, content: String) {
    if (Files.isSymbolicLink(entry)) Files.delete(entry)
    Files.createDirectories(entry)
    // not createTempFile: its owner-only permissions would stay on the installed file
    val temp = entry.resolve(".${EmbeddedSkill.FILE_NAME}.${UUID.randomUUID()}.tmp")
    try {
        Files.writeString(temp, content, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        Files.move(temp, entry.resolve(EmbeddedSkill.FILE_NAME), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(temp)
    }
}

/** Points [entry] to [target], replacing a symlink or a copy (that only holds `SKILL.md`) at [entry]. */
private fun writeLink(entry: Path, target: Path) {
    remove(entry)
    Files.createDirectories(entry.parent)
    Files.createSymbolicLink(entry, target)
}

/** Removes the symlink [entry] (not its target), or the `SKILL.md` of the copy [entry] and the directory if it is then empty. */
private fun remove(entry: Path) {
    if (Files.isSymbolicLink(entry)) {
        Files.delete(entry)
        return
    }
    Files.deleteIfExists(entry.resolve(EmbeddedSkill.FILE_NAME))
    val empty = Files.isDirectory(entry) && Files.list(entry).use { it.findAny().isEmpty }
    if (empty) Files.delete(entry)
}
