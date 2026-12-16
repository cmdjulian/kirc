package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.magenta
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.ArtifactListOutput
import de.cmdjulian.kirc.cli.service.ArtifactShowOutput

/** Where an attached artifact lives, as `artifact list` shows it. */
private val ORIGINS = mapOf(
    "buildkit" to "BuildKit index",
    "referrer" to "referrer",
    "cosign-tag" to "cosign tag",
    "config" to "image config",
)

/**
 * The rich view of `artifact list`: the image, then one row per attached artifact (kind, type, where, digest, size)
 * and the notes of lookups that failed.
 */
internal fun renderArtifactList(output: ArtifactListOutput, view: ReportView = ReportView()): String {
    view.section("Artifacts")
    view.keyValues(
        listOf(
            "Image" to "${bold(clean(output.image))} ${gray("(${clean(output.platform)})")}",
            "Digest" to gray(output.digest),
            "Repository" to output.repository?.let(::clean).orEmpty(),
        ),
    )
    view.section("Attached (${output.entries.size})")
    if (output.entries.isEmpty()) {
        view.line(gray("nothing attached: no attestations, referrers, cosign tags or inline cache"))
    } else {
        view.table(
            listOf(
                TableColumn("Kind", whole = true),
                TableColumn("Type"),
                TableColumn("Where", whole = true, style = { gray(it) }),
                TableColumn("Size", whole = true),
                TableColumn("Reference", secondary = true, style = { gray(it) }),
            ),
            output.entries.map { entry ->
                listOf(
                    entry.kind,
                    clean(entry.type),
                    ORIGINS[entry.origin] ?: entry.origin,
                    entry.size?.let(ProgressRenderer::formatBytes) ?: "–",
                    shortReference(entry.reference, output.repository) ?: entry.digest ?: "–",
                )
            },
            rowStyle = { row, column, text -> if (column == 0) kindStyle(output.entries[row].kind)(text) else text },
        )
        if (output.entries.any { it.reference != null }) view.line(gray("kirc artifact show|cat REPOSITORY@DIGEST reads one"))
    }
    output.notes.forEach { view.line(yellow(clean(it))) }
    return view.text()
}

/** The rich view of `artifact show`: what the artifact is, its files, config fields and annotations. */
internal fun renderArtifactShow(output: ArtifactShowOutput, view: ReportView = ReportView()): String {
    view.section("Artifact")
    view.keyValues(
        listOf(
            "Reference" to bold(clean(output.reference)),
            "Digest" to gray(output.digest),
            "Kind" to "${kindStyle(output.kind)(output.kindLabel)} ${gray("· " + clean(output.artifactType ?: output.configMediaType))}",
            "Size" to
                "${ProgressRenderer.formatBytes(output.size)} in ${output.files.size} ${if (output.files.size == 1) "file" else "files"}",
            "Subject" to output.subject.orEmpty(),
        ),
    )
    view.section("Files (${output.files.size})")
    if (output.files.isEmpty()) {
        view.line(gray("no files"))
    } else {
        view.table(
            listOf(
                TableColumn("Name"),
                TableColumn("Media type", secondary = true, style = { gray(it) }),
                TableColumn("Size", whole = true),
            ),
            output.files.map { listOf(clean(it.name), clean(it.mediaType), ProgressRenderer.formatBytes(it.size)) },
        )
    }
    if (output.config.isNotEmpty()) {
        view.section("Config")
        view.table(FIELD_COLUMNS, output.config.map { (key, value) -> listOf(clean(key), clean(value)) })
    }
    if (output.annotations.isNotEmpty()) {
        view.section("Annotations")
        view.table(FIELD_COLUMNS, output.annotations.map { (key, value) -> listOf(clean(key), clean(value)) })
    }
    return view.text()
}

private val FIELD_COLUMNS = listOf(TableColumn("Field", style = { gray(it) }), TableColumn("Value"))

/** [reference] without the [repository] it starts with (`@sha256:…` or `:sha256-….sig`). */
private fun shortReference(reference: String?, repository: String?): String? =
    if (reference != null && repository != null && reference.startsWith(repository)) reference.substring(repository.length) else reference

private fun kindStyle(kind: String): (String) -> String = when (kind) {
    "sbom" -> { text -> magenta(text) }
    "provenance" -> { text -> blue(text) }
    "signature" -> { text -> cyan(text) }
    "cache" -> { text -> yellow(text) }
    else -> { text -> text }
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
