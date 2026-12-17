package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.magenta
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.ArtifactCacheOutput
import de.cmdjulian.kirc.cli.service.ArtifactListOutput
import de.cmdjulian.kirc.cli.service.ArtifactShowOutput
import de.cmdjulian.kirc.cli.service.configText
import de.cmdjulian.kirc.cli.service.plural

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
                TableColumn("Size", whole = true, right = true),
                TableColumn("Reference", secondary = true, maxLines = 1, style = { gray(it) }),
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
                "${ProgressRenderer.formatBytes(output.size)} in ${plural(output.files.size, "file")}",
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
                TableColumn("Size", whole = true, right = true),
            ),
            output.files.map { listOf(clean(it.name), clean(it.mediaType), ProgressRenderer.formatBytes(it.size)) },
        )
    }
    if (output.archiveFiles.isNotEmpty()) {
        view.section("Inside the archive (${output.archiveFiles.size})")
        output.archiveFiles.take(MAX_ARCHIVE_LINES).forEach { view.line(clean(it)) }
        if (output.archiveFiles.size > MAX_ARCHIVE_LINES) {
            view.line(gray("… ${output.archiveFiles.size - MAX_ARCHIVE_LINES} more (--json lists all)"))
        }
        view.line(gray("read one with: kirc artifact cat ${clean(output.reference)} <path>"))
    }
    if (output.config.isNotEmpty()) {
        view.section("Config")
        view.table(FIELD_COLUMNS, output.config.map { (key, value) -> listOf(clean(key), clean(configText(value))) })
    }
    if (output.annotations.isNotEmpty()) {
        view.section("Annotations")
        view.table(FIELD_COLUMNS, output.annotations.map { (key, value) -> listOf(clean(key), clean(value)) })
    }
    return view.text()
}

/** The rich view of `artifact cache`: which BuildKit cache it is, its records and layers. */
internal fun renderArtifactCache(output: ArtifactCacheOutput, view: ReportView = ReportView()): String {
    view.section("Cache")
    val image = output.platform?.let { " ${gray("($it)")}" }.orEmpty()
    view.keyValues(
        listOf(
            "Reference" to "${bold(clean(output.reference))}$image",
            "Digest" to gray(output.digest),
            "Kind" to yellow(if (output.kind == "inline") "BuildKit inline cache · in the image config" else "BuildKit registry cache"),
            "Records" to "${output.records} build steps",
            "Layers" to "${output.layers.size} · ${ProgressRenderer.formatBytes(output.size)}" +
                output.configBytes?.let { gray(" · adds ${ProgressRenderer.formatBytes(it)} to the config") }.orEmpty(),
        ),
    )
    if (output.layers.isNotEmpty()) {
        view.section("Layers (${output.layers.size})")
        view.table(
            listOf(
                TableColumn("#", whole = true, style = { gray(it) }),
                TableColumn("Digest", style = { gray(it) }),
                TableColumn("Size", whole = true, right = true),
                TableColumn("Created", whole = true, secondary = true),
            ),
            output.layers.map { layer ->
                listOf(
                    "${layer.index + 1}",
                    layer.digest.substringAfter(':').take(SHORT_DIGEST),
                    layer.size?.let(ProgressRenderer::formatBytes) ?: if (layer.inImage == false) "not in image" else "–",
                    layer.createdAt?.let { clean(it.substringBefore('.').replace('T', ' ')) } ?: "–",
                )
            },
        )
    }
    if (output.kind == "inline") view.line(gray("kirc mutate --strip-inline-cache IMAGE removes it"))
    return view.text()
}

private const val SHORT_DIGEST = 12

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

/** The files of an archive layer `artifact show` lists. */
private const val MAX_ARCHIVE_LINES = 40
