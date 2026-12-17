package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.BaseImageCheck
import de.cmdjulian.kirc.cli.service.MaterialRoles
import de.cmdjulian.kirc.cli.service.ProvenanceMaterial
import de.cmdjulian.kirc.cli.service.ProvenanceSummary

/** A full sha256 digest, shortened to 12 hex digits for display. */
private val LONG_DIGEST = Regex("""sha256:([0-9a-f]{12})[0-9a-f]{52}""")

/**
 * The rich view of `artifact provenance`: where the provenance came from and how the image was built as key-value
 * rows, then the build args and the materials (each with its role in the build and, for the images the build started
 * from, whether their tag moved since) as tables, in the style of the other reports.
 */
internal fun renderProvenance(summary: ProvenanceSummary, view: ReportView = ReportView()): String {
    view.section("Provenance")
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(summary.image))} ${gray("(${clean(summary.platform)})")}",
            "Provenance" to "${predicateName(summary.predicateType)} ${gray("·")} ${clean(shortDigests(summary.source))}",
            "Signature" to signatureText(summary.verification),
            "Builder" to summary.builderId?.let(::clean).orEmpty(),
            "Build type" to summary.buildType?.let(::clean).orEmpty(),
            "Repository" to summary.sourceRepository?.let(::clean).orEmpty(),
            "Ref" to summary.sourceRef?.let(::clean).orEmpty(),
            "Commit" to summary.sourceCommit?.let(::clean).orEmpty(),
            "Entry point" to summary.entryPoint?.let(::clean).orEmpty(),
            "Frontend" to summary.frontend?.let(::clean).orEmpty(),
            "Target" to summary.target?.let(::clean).orEmpty(),
            "Started" to summary.startedOn?.let(::clean).orEmpty(),
            "Finished" to summary.finishedOn?.let(::clean).orEmpty(),
            "Reproducible" to summary.reproducible?.let { if (it) "yes" else "no" }.orEmpty(),
            "Invocation" to summary.invocationId?.let(::clean).orEmpty(),
        ),
    )
    summary.warning?.let { view.line(red("⚠ ${clean(it)}")) }
    if (summary.buildArgs.isNotEmpty()) {
        view.section("Build args (${summary.buildArgs.size})")
        view.table(
            listOf(TableColumn("Name", style = { bold(it) }, maxWidth = NAME_WIDTH), TableColumn("Value", secondary = true)),
            summary.buildArgs.map { (key, value) -> listOf(clean(key), clean(value)) },
        )
    }
    if (summary.materials.isNotEmpty()) {
        view.section("Materials (${summary.materials.size})")
        materialsTable(summary.materials, view)
        val moved = summary.materials.filter { it.baseImage?.status == "updated" }.map { it.role }.toSet()
        if (MaterialRoles.BASE_IMAGE in moved || MaterialRoles.IMAGE in moved) {
            view.line(yellow("⚠ The base image moved since the build: rebuild to pick it up."))
        } else if (MaterialRoles.BUILD_STAGE in moved) {
            view.line(gray("A build stage moved since the build (build-time only)."))
        }
    }
    notes(summary.notes, view)
    return view.text()
}

private fun materialsTable(materials: List<ProvenanceMaterial>, view: ReportView) {
    val checked = materials.any { it.baseImage != null }
    val columns = listOfNotNull(
        TableColumn("Role", whole = true, style = { gray(it) }),
        TableColumn("Material", style = { bold(it) }),
        TableColumn("Digest", whole = true, style = { gray(it) }),
        TableColumn("Tag now", secondary = true).takeIf { checked },
    )
    val cells = materials.map { material ->
        listOfNotNull(
            roleText(material.role),
            clean(material.image ?: material.uri),
            material.digest?.substringAfter(':')?.take(SHORT_DIGEST)?.let(::clean) ?: "-",
            (material.baseImage?.let(::checkText) ?: "-").takeIf { checked },
        )
    }
    view.table(columns, cells) { row, column, text ->
        if (column == STATUS_COLUMN && checked) styleCheck(materials[row].baseImage, text) else text
    }
}

/** A [MaterialRoles] value as words: `base image`, `build stage`, `build tool`. */
internal fun roleText(role: String): String = when (role) {
    MaterialRoles.BASE_IMAGE -> "base image"
    MaterialRoles.BUILD_STAGE -> "build stage"
    MaterialRoles.IMAGE -> "image"
    MaterialRoles.BUILD_TOOL -> "build tool"
    else -> role
}

/** The result of a base image lookup in a few words: `current`, `updated sha256:…`, `missing`, `unknown: why`. */
private fun checkText(check: BaseImageCheck): String = when (check.status) {
    "current" -> "✔ current"
    "updated" -> "⚠ moved to " + (check.currentDigest?.substringAfter(':')?.take(SHORT_DIGEST)?.let(::clean) ?: "another image")
    "pinned" -> "pinned by digest"
    "missing" -> "✘ tag gone"
    else -> "? " + clean(check.message ?: check.status)
}

private fun styleCheck(check: BaseImageCheck?, text: String): String = when (check?.status) {
    "current" -> green(text)
    "updated" -> yellow(text)
    "missing" -> red(text)
    else -> gray(text)
}

private fun signatureText(verification: String): String = when (verification) {
    "verified" -> green("verified") + gray(" (cosign attestation, signer not pinned)")
    "unverified" -> red("signature NOT verified")
    "unsigned" -> yellow("unsigned") + gray(" (no signature covers it)")
    else -> clean(verification)
}

private fun shortDigests(text: String): String = LONG_DIGEST.replace(text) { "sha256:${it.groupValues[1]}…" }

/** The plain-text view of [summary] for `--plain`: one `key: value` line per known field, then the build args and materials. */
internal fun provenanceLines(summary: ProvenanceSummary): List<String> = buildList {
    fun field(name: String, value: Any?) {
        if (value != null) add("${"$name:".padEnd(FIELD_WIDTH)} $value")
    }
    field("image", "${summary.image} (${summary.platform})")
    field("provenance", "${summary.predicateType} from ${summary.source}")
    field("signature", summary.verification.takeIf { it.isNotEmpty() })
    field("builder", summary.builderId)
    field("build type", summary.buildType)
    field("repository", summary.sourceRepository)
    field("ref", summary.sourceRef)
    field("commit", summary.sourceCommit)
    field("entry point", summary.entryPoint)
    field("frontend", summary.frontend)
    field("target", summary.target)
    field("started", summary.startedOn)
    field("finished", summary.finishedOn)
    field("reproducible", summary.reproducible)
    field("invocation", summary.invocationId)
    if (summary.buildArgs.isNotEmpty()) {
        add("build args:")
        summary.buildArgs.forEach { (key, value) -> add("  $key=$value") }
    }
    if (summary.materials.isNotEmpty()) {
        add("materials:")
        summary.materials.forEach { add("  " + materialLine(it)) }
    }
    summary.notes.forEach { add("note: $it") }
    summary.warning?.let { add("warning: $it") }
}

/** `<role> <image or uri> <digest> [<check>]`, e.g. `base-image alpine:3.20 sha256:… [current]`. */
private fun materialLine(material: ProvenanceMaterial): String = buildString {
    append(material.role).append(' ')
    append(material.image ?: material.uri)
    material.digest?.let { append(" ").append(it) }
    material.baseImage?.let { check ->
        append("  [").append(check.status)
        check.currentDigest?.let { append(": tag now at ").append(it) }
        if (check.currentDigest == null) check.message?.let { append(": ").append(it) }
        append("]")
    }
}

private const val FIELD_WIDTH = 13
private const val SHORT_DIGEST = 12
private const val NAME_WIDTH = 32

/** The index of the `Tag now` column of the materials table. */
private const val STATUS_COLUMN = 3

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
