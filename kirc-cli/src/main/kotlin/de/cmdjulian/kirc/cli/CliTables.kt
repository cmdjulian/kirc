package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.BorderType
import com.github.ajalt.mordant.rendering.OverflowWrap
import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.magenta
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.Whitespace
import com.github.ajalt.mordant.rendering.Widget
import com.github.ajalt.mordant.table.Borders
import com.github.ajalt.mordant.table.ColumnWidth
import com.github.ajalt.mordant.table.SectionBuilder
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import de.cmdjulian.kirc.cli.service.plural
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

internal data class PlatformRow(
    val platform: String,
    val digest: String,
    val sizeBytes: Long,
    val mediaType: String,
    /** The kinds of a BuildKit attestation entry (sbom, provenance, ...), empty for images. */
    val attestationKinds: List<String> = emptyList(),
)

/** A layer of the inspect view; [uncompressedSizeBytes] is only estimated on request (see `estimateUncompressedSize`). */
internal data class LayerRow(
    val index: Int,
    val digest: String,
    val mediaType: String,
    val sizeBytes: Long,
    val uncompressedSizeBytes: Long? = null,
)

internal data class HistoryRow(val index: Int, val created: String, val emptyLayer: Boolean, val command: String)

internal data class AttestationBlob(val kind: String, val mediaType: String, val predicateType: String?, val digest: String)

internal data class InspectViewData(
    val repository: String,
    val reference: String,
    val digest: String,
    val selectedManifestDigest: String,
    val isIndex: Boolean,
    val mediaType: String,
    val configDigest: String,
    val configSizeBytes: Long,
    val architecture: String,
    val os: String,
    val variant: String? = null,
    val platformSelection: String,
    val created: String,
    val totalSizeBytes: Long,
    val layers: List<LayerRow>,
    val history: List<HistoryRow>,
    val repoTags: List<String>,
    val platforms: List<PlatformRow>,
    val labels: Map<String, String>,
    val annotations: Map<String, String>,
    val env: List<String>,
    val entrypoint: List<String>,
    val cmd: List<String>,
    val workingDir: String?,
    val user: String?,
    val exposedPorts: List<String>,
    val author: String? = null,
    val volumes: List<String> = emptyList(),
    val stopSignal: String? = null,
    val healthcheck: List<String> = emptyList(),
    val attestations: List<AttestationBlob> = emptyList(),
    /** The sha256-* signature, attestation and referrer tags left out of [repoTags]. */
    val hiddenTagCount: Int = 0,
) {
    /** The estimated uncompressed size of all layers, `null` unless every layer's size is known. */
    val uncompressedSizeBytes: Long?
        get() = layers.map { it.uncompressedSizeBytes }.takeIf { it.isNotEmpty() && null !in it }?.sumOf { it ?: 0L }
}

@Serializable
internal data class CatalogRow(
    val index: Int,
    val repository: String,
    val tagCount: Int?,
    val sampleTags: List<String>,
    val latestDigest: String = "",
    val latestPlatforms: String = "",
    val latestSizeBytes: Long? = null,
    val latestCreated: String = "",
)

/** One tag of `ls --details`; [labels], [annotations] and [env] are only read (and only encoded) with `--wide`. */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
internal data class TagRow(
    val tag: String,
    val digest: String,
    val platforms: String,
    val sizeBytes: Long?,
    val layerCount: Int?,
    val created: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val labels: Map<String, String> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val annotations: Map<String, String> = emptyMap(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val env: List<String> = emptyList(),
    /** Why the tag's metadata could not be read, `null` when it was. */
    val error: String? = null,
)

internal object CliTables {
    private const val SHORT_TREE_DIGEST = 12
    private val ANSI_ESCAPE = Regex("\u001B\\[[0-9;]*m")

    private val terminal get() = stdoutTerminal

    /**
     * Rich rendering for `inspect`. Every registry-supplied string is passed through [sanitizeForTerminal] first:
     * Mordant strips 7-bit escape sequences but passes C1 controls (`\u009b` CSI), backspace and BEL to the terminal.
     */
    fun renderInspect(view: InspectViewData, wide: Boolean = false) {
        val data = view.sanitizedForTerminal()
        renderInspectSummary(data)

        renderManifestTree(data)
        renderRuntimeConfig(data)
        renderLayersAndHistory(data, wide)

        renderKeyValueTable("Labels (${data.labels.size})", data.labels)
        renderKeyValueTable("Annotations (${data.annotations.size})", data.annotations)

        val envPairs = data.env.associate { entry ->
            val eq = entry.indexOf('=')
            if (eq > 0) entry.substring(0, eq) to entry.substring(eq + 1) else entry to ""
        }
        renderKeyValueTable("Environment (${data.env.size})", envPairs)
        renderAttestations(data.attestations)
        terminal.println()
    }

    private fun renderInspectSummary(data: InspectViewData) {
        val summary = table {
            borderType = BorderType.ROUNDED
            tableBorders = Borders.NONE
            cellBorders = Borders.NONE
            column(0) {
                width = ColumnWidth.Fixed(12)
                whitespace = Whitespace.NOWRAP
            }
            column(1) {
                whitespace = Whitespace.NORMAL
                overflowWrap = OverflowWrap.BREAK_WORD
            }
            body {
                val kindText = if (data.isIndex) {
                    "Multi-platform Index (${plural(data.platforms.size, "entry", "entries")})"
                } else {
                    "Single Image Manifest"
                }
                row(gray("Repository"), bold(data.repository))
                row(gray("Reference"), cyan(data.reference))
                row(gray("Kind"), yellow(kindText))
                row(gray("Digest"), data.digest)
                row(gray("Media Type"), data.mediaType)
                row(gray("Platform"), "${platformText(data.os, data.architecture, data.variant)} ${gray("(${data.platformSelection})")}")
                val baseName = data.ociMeta("org.opencontainers.image.base.name")
                val baseDigest = data.ociMeta("org.opencontainers.image.base.digest")
                if (baseName != null || baseDigest != null) {
                    val baseText = listOfNotNull(baseName, baseDigest?.let { "@$it" }).joinToString("")
                    row(gray("Base Image"), cyan(baseText))
                }
                renderSummaryOciMetadata(data)
                if (data.created.isNotEmpty()) {
                    row(gray("Created"), data.created)
                }
                val uncompressed = data.uncompressedSizeBytes?.let { " · ~${ProgressRenderer.formatBytes(it)} uncompressed" }.orEmpty()
                val compressed = ProgressRenderer.formatBytes(data.totalSizeBytes)
                row(gray("Size"), "${green(compressed)} (${data.totalSizeBytes} bytes, ${plural(data.layers.size, "layer")})$uncompressed")
                if (data.repoTags.isNotEmpty()) {
                    val shown = data.repoTags.take(15).joinToString(", ")
                    val more = listOfNotNull(
                        (data.repoTags.size - 15).takeIf { it > 0 }?.let { "+$it more" },
                        data.hiddenTagCount.takeIf { it > 0 }?.let { "$it sha256-* signature tags not shown" },
                    ).joinToString(" · ")
                    row(gray("Tags"), if (more.isEmpty()) shown else "$shown ${gray("($more)")}")
                }
            }
        }
        printSectionTitle("Image Details", first = true)
        printIndented(summary)
    }

    private fun SectionBuilder.renderSummaryOciMetadata(data: InspectViewData) {
        data.ociMeta("org.opencontainers.image.title")?.let { row(gray("Title"), bold(it)) }
        data.ociMeta("org.opencontainers.image.description")?.let { row(gray("Description"), it) }
        data.ociMeta("org.opencontainers.image.version")?.let { row(gray("Version"), it) }
        data.ociMeta("org.opencontainers.image.revision")?.let { row(gray("Revision"), it) }
        data.ociMeta("org.opencontainers.image.source")?.let { row(gray("Source"), cyan(it)) }
        data.ociMeta("org.opencontainers.image.url")?.let { row(gray("URL"), cyan(it)) }
        data.ociMeta("org.opencontainers.image.documentation")?.let { row(gray("Docs"), cyan(it)) }
        data.ociMeta("org.opencontainers.image.licenses")?.let { row(gray("Licenses"), it) }
        data.ociMeta("org.opencontainers.image.vendor")?.let { row(gray("Vendor"), it) }
        val maintainer = listOfNotNull(
            data.author?.takeIf { it.isNotBlank() },
            data.ociMeta("org.opencontainers.image.authors")?.takeIf { it.isNotBlank() },
        ).distinct().joinToString(" · ")
        if (maintainer.isNotEmpty()) {
            row(gray("Maintainer"), maintainer)
        }
    }

    private fun renderRuntimeConfig(data: InspectViewData) {
        printSectionTitle("Runtime Config")
        printIndented(
            sectionTable(expand = 1) {
                column(0) {
                    width = ColumnWidth.Fixed(14)
                    whitespace = Whitespace.NOWRAP
                }
                column(1) {
                    whitespace = Whitespace.NORMAL
                    overflowWrap = OverflowWrap.BREAK_WORD
                }
                header {
                    row(bold("Field"), bold("Value"))
                }
                body {
                    for ((field, value) in runtimeConfigRows(data)) {
                        row(gray(field), if (field == "User" && data.user.isNullOrEmpty()) gray(value) else value)
                    }
                }
            },
        )
    }

    /**
     * Line-oriented plain rendering for `inspect --plain`.
     *
     * Every registry-supplied string (labels, annotations, env, history, attestation payloads, ...) is passed through
     * [sanitizeForTerminal] so a hostile image cannot inject escape sequences or forge extra output lines.
     */
    fun renderInspectPlain(data: InspectViewData) {
        fun emit(line: String) = println(sanitizeForTerminal(line, keepTabs = true))
        emit("Repository: ${data.repository}")
        emit("Reference: ${data.reference}")
        emit(
            "Kind: ${if (data.isIndex) "Multi-platform Index (${plural(data.platforms.size, "entry", "entries")})" else "Single Image Manifest"}",
        )
        emit("Digest: ${data.digest}")
        emit("Platform: ${platformText(data.os, data.architecture, data.variant)} (${data.platformSelection})")
        data.ociMeta("org.opencontainers.image.title")?.let { emit("Title: $it") }
        data.ociMeta("org.opencontainers.image.description")?.let { emit("Description: $it") }
        data.ociMeta("org.opencontainers.image.version")?.let { emit("Version: $it") }
        data.ociMeta("org.opencontainers.image.revision")?.let { emit("Revision: $it") }
        data.ociMeta("org.opencontainers.image.source")?.let { emit("Source: $it") }
        data.ociMeta("org.opencontainers.image.url")?.let { emit("URL: $it") }
        data.ociMeta("org.opencontainers.image.documentation")?.let { emit("Docs: $it") }
        data.ociMeta("org.opencontainers.image.licenses")?.let { emit("Licenses: $it") }
        data.ociMeta("org.opencontainers.image.vendor")?.let { emit("Vendor: $it") }
        val maintainer = listOfNotNull(
            data.author?.takeIf { it.isNotBlank() },
            data.ociMeta("org.opencontainers.image.authors")?.takeIf { it.isNotBlank() },
        ).distinct().joinToString(" · ")
        if (maintainer.isNotEmpty()) emit("Maintainer: $maintainer")
        emit("Created: ${data.created}")
        emit("Size: ${data.totalSizeBytes}")
        data.uncompressedSizeBytes?.let { emit("UncompressedSize: $it") }
        emit("Layers: ${data.layers.size}")
        for (layer in data.layers) {
            val uncompressed = layer.uncompressedSizeBytes?.let { " uncompressed=$it" }.orEmpty()
            emit("Layer[${layer.index}]: ${layer.digest} ${layer.sizeBytes} ${layer.mediaType}$uncompressed")
        }
        for ((field, value) in runtimeConfigRows(data)) emit("$field: $value")
        for (h in data.history) {
            emit("History[${h.index}]: ${h.created} empty=${h.emptyLayer} ${h.command}")
        }
        for ((k, v) in data.labels) emit("Label: $k=$v")
        for ((k, v) in data.annotations) emit("Annotation: $k=$v")
        for (e in data.env) emit("Env: $e")
        for (att in data.attestations) {
            emit("Attestation[${att.kind}]: ${att.digest} ${att.mediaType} ${att.predicateType.orEmpty()}".trim())
        }
    }

    /** Rich table for `ls <registry>`; registry-supplied names are passed through [sanitizeForTerminal]. */
    fun renderCatalogTable(registryName: String, catalogRows: List<CatalogRow>, wide: Boolean, totalRepos: Int) {
        val registry = sanitizeForTerminal(registryName)
        val rows = catalogRows.map { it.sanitizedForTerminal() }
        printSectionTitle("Repositories in $registry ($totalRepos)", first = true)
        val dash: (String) -> String = { if (it.trim() == "-") gray(it) else green(it) }
        val columns = if (wide) {
            listOf(
                TableColumn("#", whole = true, style = { gray(it) }),
                TableColumn("Repository", style = { cyan(it) }),
                TableColumn("Tags", whole = true, style = dash),
                TableColumn("Latest Digest", whole = true, style = { gray(it) }),
                TableColumn("Platforms"),
                TableColumn("Size", whole = true, right = true, style = dash),
                TableColumn("Created", whole = true, style = { gray(it) }),
                TableColumn("Latest Tags", secondary = true, style = { if (it == "-") gray(it) else it }),
            )
        } else {
            listOf(
                TableColumn("#", whole = true, style = { gray(it) }),
                TableColumn("Repository", style = { cyan(it) }),
                TableColumn("Tags", whole = true, style = dash),
                TableColumn("Latest Tags", secondary = true, style = { if (it == "-") gray(it) else it }),
            )
        }
        val cells = rows.map { r ->
            val count = r.tagCount?.toString() ?: "-"
            val sample = r.sampleTags.joinToString(", ").ifEmpty { "-" }
            if (wide) {
                val shortDigest = r.latestDigest.removePrefix("sha256:").take(12).ifEmpty { "-" }
                val size = r.latestSizeBytes?.let { ProgressRenderer.formatBytes(it) } ?: "-"
                listOf(
                    r.index.toString(),
                    r.repository,
                    count,
                    shortDigest,
                    r.latestPlatforms.ifEmpty { "-" },
                    size,
                    displayTimestamp(r.latestCreated),
                    sample,
                )
            } else {
                listOf(r.index.toString(), r.repository, count, sample)
            }
        }
        val caption = if (rows.size <
            totalRepos
        ) {
            "Showing ${rows.size} of ${plural(totalRepos, "repository", "repositories")} (use --all or --limit to show more)"
        } else {
            null
        }
        printIndented(fittedTable(columns, cells, caption))
        terminal.println()
    }

    /** Rich table for `ls <repository>`; registry-supplied tags and metadata are passed through [sanitizeForTerminal]. */
    fun renderTagsTable(repoName: String, tagRows: List<TagRow>, wide: Boolean, totalTags: Int) {
        val repo = sanitizeForTerminal(repoName)
        val rows = tagRows.map { it.sanitizedForTerminal() }
        printSectionTitle("Tags in $repo ($totalTags)", first = true)
        val columns = listOf(
            TableColumn("Tag", style = { cyan(it) }),
            TableColumn("Digest", whole = true, style = { gray(it) }),
            TableColumn("Platforms"),
            TableColumn("Size", whole = true, right = true, style = { if (it.trim() == "-") gray(it) else green(it) }),
            TableColumn("Layers", whole = true),
            TableColumn("Created", whole = true, style = { gray(it) }),
        )
        val cells = rows.map { r ->
            listOf(
                r.tag,
                r.digest.removePrefix("sha256:").take(12),
                r.error ?: r.platforms,
                r.sizeBytes?.let { ProgressRenderer.formatBytes(it) } ?: "-",
                r.layerCount?.toString() ?: "-",
                displayTimestamp(r.created),
            )
        }
        val caption = if (rows.size <
            totalTags
        ) {
            "Showing ${rows.size} of ${plural(totalTags, "tag")} (use --all or --limit to show more)"
        } else {
            null
        }
        printIndented(fittedTable(columns, cells, caption))
        if (wide) {
            for (r in rows) {
                if (r.labels.isEmpty() && r.annotations.isEmpty() && r.env.isEmpty()) continue
                printSectionTitle("Details for ${r.tag}")
                printIndented(
                    sectionTable(expand = 2) {
                        header {
                            row(bold("Section"), bold("Key"), bold("Value"))
                        }
                        body {
                            for ((k, v) in r.labels.toSortedMap()) row(gray("Label"), cyan(k), v)
                            for ((k, v) in r.annotations.toSortedMap()) row(gray("Annotation"), cyan(k), v)
                            for (entry in r.env) {
                                val eq = entry.indexOf('=')
                                if (eq > 0) {
                                    row(gray("Env"), cyan(entry.substring(0, eq)), entry.substring(eq + 1))
                                } else {
                                    row(gray("Env"), cyan(entry), "")
                                }
                            }
                        }
                    },
                )
            }
        }
        terminal.println()
    }

    private fun renderManifestTree(data: InspectViewData) {
        printSectionTitle("Manifest Tree")
        // full digests and media types where they fit; on a narrower terminal short digests and no media types, so no
        // line runs past the edge (--raw and --json keep everything)
        val full = manifestTreeLines(data, compact = false)
        val width = reportWidth(terminal)
        val lines = if (full.any { visibleLength(it) > width }) manifestTreeLines(data, compact = true) else full
        lines.forEach { terminal.println(it) }
    }

    private fun manifestTreeLines(data: InspectViewData, compact: Boolean): List<String> = buildList {
        fun digest(value: String): String = if (compact) value.removePrefix("sha256:").take(SHORT_TREE_DIGEST) else value
        val layersSize = ProgressRenderer.formatBytes(data.layers.sumOf { it.sizeBytes })
        val cfgSize = ProgressRenderer.formatBytes(data.configSizeBytes)
        if (data.isIndex && data.platforms.isNotEmpty()) {
            add("  ${cyan(data.reference)} ${gray("(index ${digest(data.digest)} · ${plural(data.platforms.size, "entry", "entries")})")}")
            val selectedIdx = data.platforms.indexOfFirst { it.digest == data.selectedManifestDigest }
            data.platforms.forEachIndexed { idx, p ->
                val isLast = idx == data.platforms.lastIndex
                val branch = if (isLast) "└──" else "├──"
                val childPrefix = if (isLast) "    " else "│   "
                val isSelected = idx == selectedIdx
                val marker = if (isSelected) green("▸ ") else "  "
                val badge = if (isSelected) "  ${green("[inspecting]")}" else ""
                val attestation = attestationLabel(p, data.platforms)
                // an attestation's kinds are shown as tags in front, not again in the media type
                val mediaType = if (attestation != null) "BuildKit attestation" else p.mediaType
                val media = if (mediaType.isNotEmpty() && !compact) " · $mediaType" else ""
                add(
                    "  ${gray(branch)} $marker${attestation ?: bold(p.platform)} " +
                        "${gray("(manifest ${digest(p.digest)} · ${ProgressRenderer.formatBytes(p.sizeBytes)}$media)")}$badge",
                )
                if (isSelected) {
                    add("  ${gray("$childPrefix├──")} config ${gray("(${digest(data.configDigest)} · $cfgSize)")}")
                    add("  ${gray("$childPrefix└──")} layers ${gray("(${data.layers.size} · $layersSize)")}")
                }
            }
        } else {
            add(
                "  ${cyan(data.reference)} ${gray("(manifest ${digest(data.digest)} · ${data.os}/${data.architecture})")}  " +
                    green("[inspecting]"),
            )
            add("  ${gray("├──")} config ${gray("(${digest(data.configDigest)} · $cfgSize)")}")
            add("  ${gray("└──")} layers ${gray("(${data.layers.size} · $layersSize)")}")
        }
    }

    private fun visibleLength(line: String): Int = line.replace(ANSI_ESCAPE, "").length

    /**
     * The tree label of a BuildKit attestation entry: the platform image it belongs to and its kinds as colored tags
     * (`attestation → linux/amd64  [sbom] [provenance]`); null for an image entry.
     */
    private fun attestationLabel(row: PlatformRow, all: List<PlatformRow>): String? {
        if (!row.platform.startsWith("attestation")) return null
        val subject = row.platform.substringAfter("(", "").substringBefore(")")
        val target = all.firstOrNull { subject.isNotEmpty() && it.digest.removePrefix("sha256:").startsWith(subject) }?.platform
        val tags = row.attestationKinds.ifEmpty { listOf("attestation") }.joinToString(" ") { kind ->
            val style = when (kind) {
                "sbom" -> magenta
                "provenance" -> blue
                "cache" -> yellow
                else -> gray
            }
            style("[$kind]")
        }
        return "${bold("attestation")}${target?.let { " → $it" } ?: subject.takeIf { it.isNotEmpty() }?.let { " → $it" }.orEmpty()}  $tags"
    }

    /** The layers next to the build steps that made them, see [layerHistoryTable]. */
    private fun renderLayersAndHistory(data: InspectViewData, wide: Boolean) {
        if (data.layers.isEmpty() && data.history.isEmpty()) return
        val sumLayersBytes = data.layers.sumOf { it.sizeBytes }
        val title = if (data.history.isNotEmpty()) {
            val counts = "${plural(data.layers.size, "layer")} · ${plural(data.history.size, "step")}"
            "Layers & Build History ($counts · ${ProgressRenderer.formatBytes(sumLayersBytes)})"
        } else {
            "Layers (${data.layers.size} · ${ProgressRenderer.formatBytes(sumLayersBytes)})"
        }
        printSectionTitle(title)
        val table = layerHistoryTable(data, wide, contentWidth())
        printIndented(table.widget)
        if (table.stageInferred) {
            terminal.println("  ${gray("note: Stage (base vs app) inferred heuristically from builder/timestamps")}")
        }
        if (table.cut) terminal.println("  ${gray("long commands are cut after $COMMAND_LINES lines; --wide prints them in full")}")
    }

    private fun printIndented(widget: Widget) {
        val scoped = Terminal(ansiLevel = terminal.terminalInfo.ansiLevel, width = contentWidth())
        for (line in scoped.render(widget).lines()) {
            val trimmed = line.trimEnd()
            terminal.println(if (trimmed.isEmpty()) "" else "  $trimmed")
        }
    }

    /** A section title after two blank lines; the [first] section of a report starts at the top, like [ReportView]. */
    private fun printSectionTitle(title: String, first: Boolean = false) {
        if (!first) {
            terminal.println()
            terminal.println()
        }
        terminal.println(sectionTitleLine(title, terminal))
    }

    private fun fittedTable(
        columns: List<TableColumn>,
        cells: List<List<String>>,
        caption: String?,
        rowStyle: (row: Int, column: Int, text: String) -> String = { _, _, text -> text },
    ): Widget = fittedTable(columns, cells, caption, contentWidth(), rowStyle)

    private fun contentWidth(): Int = contentWidth(terminal)

    private fun renderKeyValueTable(title: String, entries: Map<String, String>) {
        printSectionTitle(title)
        if (entries.isEmpty()) {
            terminal.println("  ${gray("(none)")}")
            return
        }
        printIndented(
            sectionTable(expand = 1) {
                column(0) {
                    whitespace = Whitespace.NORMAL
                    overflowWrap = OverflowWrap.BREAK_WORD
                }
                column(1) {
                    whitespace = Whitespace.NORMAL
                    overflowWrap = OverflowWrap.BREAK_WORD
                }
                header {
                    row(bold("Key"), bold("Value"))
                }
                body {
                    for ((k, v) in entries.toSortedMap()) {
                        row(cyan(k), v)
                    }
                }
            },
        )
    }

    /** The referrers of the image, one line each tagged with its kind; `kirc artifact` and `kirc verify` read them. */
    private fun renderAttestations(attestations: List<AttestationBlob>) {
        if (attestations.isEmpty()) return
        printSectionTitle("Attestations (${attestations.size})")
        val kindWidth = attestations.maxOf { it.kind.length }
        for (att in attestations) {
            val pred = att.predicateType?.let { " · $it" }.orEmpty()
            terminal.println("  ${bold(cyan(att.kind.padEnd(kindWidth)))}  ${att.digest} ${gray("${att.mediaType}$pred")}")
        }
    }
}

/** The layers table of `inspect` rendered for [width] columns, see [layerHistoryTable]. */
internal class LayerHistoryTable(val widget: Widget, val columns: List<String>, val stageInferred: Boolean, val cut: Boolean)

/**
 * The layers of [data] next to the build steps that made them. The command takes what the other columns leave: on a
 * narrow terminal the Distribution, Created, Share and Stage columns are left out (in that order) until it gets
 * [MIN_COMMAND_WIDTH]; a command longer than [COMMAND_LINES] lines is cut with `…` unless [wide].
 */
internal fun layerHistoryTable(data: InspectViewData, wide: Boolean, width: Int): LayerHistoryTable {
    val totalLayersBytes = data.layers.sumOf { it.sizeBytes }.coerceAtLeast(1L)
    val appStartIdx = detectAppBuildStartIndex(data.history)
    val rows = layerHistoryRows(data, appStartIdx, totalLayersBytes)
    val columns = LayerColumn.entries.filter { it != LayerColumn.STAGE || appStartIdx != null }.toMutableList()
    fun commandWidth() = width - columns.sumOf { column ->
        if (column ==
            LayerColumn.COMMAND
        ) {
            2
        } else {
            maxOf(column.header.length, rows.maxOfOrNull { it.cells.getValue(column).length } ?: 0) + 2
        }
    }
    for (droppable in listOf(LayerColumn.DISTRIBUTION, LayerColumn.CREATED, LayerColumn.SHARE, LayerColumn.STAGE)) {
        if (commandWidth() >= MIN_COMMAND_WIDTH) break
        columns.remove(droppable)
    }
    val widget = fittedTable(
        columns.map { column ->
            when (column) {
                LayerColumn.COMMAND -> TableColumn(column.header, maxLines = if (wide) 0 else COMMAND_LINES)
                LayerColumn.SIZE, LayerColumn.SHARE -> TableColumn(column.header, whole = true, right = true)
                else -> TableColumn(column.header, whole = true)
            }
        },
        rows.map { row -> columns.map { row.cells.getValue(it) } },
        caption = null,
        width,
    ) { r, c, text -> layerCellStyle(rows[r], columns[c], text) }
    val cut = !wide && rows.any { row ->
        wrapCell(row.cells.getValue(LayerColumn.COMMAND), commandWidth().coerceAtLeast(1)).size > COMMAND_LINES
    }
    return LayerHistoryTable(widget, columns.map { it.header }, appStartIdx != null && LayerColumn.STAGE in columns, cut)
}

private val LAYER_COLORS = listOf(cyan, green, yellow, magenta, blue)

/** The style of a cell of the layers table: a layer's bar in its color, the cells of a step without a layer gray. */
private fun layerCellStyle(row: LayerHistoryRow, column: LayerColumn, text: String): String {
    val color = row.layer?.let { LAYER_COLORS[it % LAYER_COLORS.size] }
    return when {
        column == LayerColumn.DISTRIBUTION && color != null ->
            text.map { if (it == '█') color(it.toString()) else gray(it.toString()) }.joinToString("")

        column == LayerColumn.STAGE -> if (text == "app") cyan(text) else gray(text)

        row.layer == null || text.trim() == "-" -> gray(text)

        column == LayerColumn.LAYER -> cyan(text)

        column == LayerColumn.SIZE -> green(text)

        column == LayerColumn.COMMAND || column == LayerColumn.SHARE -> text

        else -> gray(text)
    }
}

/** A row of the layers table: its plain [cells] and the index of its [layer] (`null` for a step without one). */
private class LayerHistoryRow(val cells: Map<LayerColumn, String>, val layer: Int?)

private fun layerHistoryRows(data: InspectViewData, appStartIdx: Int?, totalLayersBytes: Long): List<LayerHistoryRow> {
    var layerIdx = 0
    var cumulativeBytes = 0L
    val rows = ArrayList<LayerHistoryRow>()
    fun layerRow(step: String, stage: String, created: String, command: String) {
        val layer = data.layers[layerIdx]
        rows += LayerHistoryRow(
            mapOf(
                LayerColumn.STEP to step,
                LayerColumn.STAGE to stage,
                LayerColumn.CREATED to created,
                LayerColumn.LAYER to "#${layer.index}",
                LayerColumn.DIGEST to layer.digest.removePrefix("sha256:").take(12),
                LayerColumn.SIZE to ProgressRenderer.formatBytes(layer.sizeBytes),
                LayerColumn.SHARE to String.format(Locale.US, "%5.1f%%", layer.sizeBytes * 100.0 / totalLayersBytes),
                LayerColumn.DISTRIBUTION to waterfallBar(cumulativeBytes, layer.sizeBytes, totalLayersBytes),
                LayerColumn.COMMAND to command,
            ),
            layerIdx,
        )
        cumulativeBytes += layer.sizeBytes
        layerIdx++
    }
    data.history.forEachIndexed { stepIdx, h ->
        val stage = if (stepIdx < (appStartIdx ?: 0)) "base" else "app"
        val created = displayTimestamp(h.created)
        if (!h.emptyLayer && layerIdx < data.layers.size) {
            layerRow(h.index.toString(), stage, created, h.command.ifEmpty { "-" })
        } else {
            rows += LayerHistoryRow(
                mapOf(
                    LayerColumn.STEP to h.index.toString(),
                    LayerColumn.STAGE to stage,
                    LayerColumn.CREATED to created,
                    LayerColumn.LAYER to "-",
                    LayerColumn.DIGEST to "-",
                    LayerColumn.SIZE to "-",
                    LayerColumn.SHARE to "-",
                    LayerColumn.DISTRIBUTION to "░".repeat(BAR_WIDTH),
                    LayerColumn.COMMAND to h.command.ifEmpty { "-" },
                ),
                null,
            )
        }
    }
    while (layerIdx < data.layers.size) layerRow("-", "-", "-", "-")
    return rows
}

/** A bar of [BAR_WIDTH] cells, `█` where the layer's bytes lie in the image, `░` elsewhere. */
private fun waterfallBar(startBytes: Long, sizeBytes: Long, totalBytes: Long, width: Int = BAR_WIDTH): String {
    val startCol = ((startBytes.toDouble() / totalBytes) * width).toInt().coerceIn(0, width - 1)
    val endCol = (((startBytes + sizeBytes).toDouble() / totalBytes) * width).toInt()
        .coerceIn(if (sizeBytes > 0) startCol + 1 else startCol, width)
    val fill = if (sizeBytes > 0) "█".repeat((endCol - startCol).coerceAtLeast(1)) else ""
    return "░".repeat(startCol) + fill + "░".repeat((width - endCol).coerceAtLeast(0))
}

/**
 * An ISO timestamp of a registry or image (`2026-12-07T09:24:50.161828185Z`) as `2026-12-07 09:24:50Z`, which does not
 * wrap in a table; `-` for none, the first 20 characters of one that does not parse.
 */
internal fun displayTimestamp(raw: String): String {
    if (raw.isEmpty()) return "-"
    val parsed = runCatching { Instant.parse(raw) }.getOrNull() ?: return raw.take(20)
    return parsed.truncatedTo(ChronoUnit.SECONDS).toString().replace('T', ' ')
}

/** The columns of the layers table of `inspect`, in their order. */
private enum class LayerColumn(val header: String) {
    STEP("Step"),
    STAGE("Stage"),
    CREATED("Created"),
    LAYER("Layer"),
    DIGEST("Digest"),
    SIZE("Size"),
    SHARE("Share"),
    DISTRIBUTION("Distribution"),
    COMMAND("Command"),
}

/** The narrowest the command column of the layers table gets before other columns are left out. */
private const val MIN_COMMAND_WIDTH = 60

/** The lines a layer's command takes at most, unless `--wide`. */
private const val COMMAND_LINES = 3

/** The width of the Distribution bar. */
private const val BAR_WIDTH = 20

/** What a container runs as when the image config names no user. */
internal const val DEFAULT_USER: String = "root (default)"

/**
 * The runtime config of [data] as field/value pairs for the inspect views: the user (`root (default)` when unset)
 * always, then the working directory, entrypoint, cmd, ports, volumes, stop signal and healthcheck that are set.
 */
internal fun runtimeConfigRows(data: InspectViewData): List<Pair<String, String>> = listOfNotNull(
    "User" to (data.user?.ifEmpty { null } ?: DEFAULT_USER),
    data.workingDir?.ifEmpty { null }?.let { "WorkingDir" to it },
    data.entrypoint.takeIf { it.isNotEmpty() }?.let { "Entrypoint" to it.joinToString(" ") },
    data.cmd.takeIf { it.isNotEmpty() }?.let { "Cmd" to it.joinToString(" ") },
    data.exposedPorts.takeIf { it.isNotEmpty() }?.let { "ExposedPorts" to it.joinToString(", ") },
    data.volumes.takeIf { it.isNotEmpty() }?.let { "Volumes" to it.joinToString(", ") },
    data.stopSignal?.ifEmpty { null }?.let { "StopSignal" to it },
    data.healthcheck.takeIf { it.isNotEmpty() }?.let { "Healthcheck" to it.joinToString(" ") },
)

/**
 * A platform as `os/architecture[/variant]`, the way `--platform` takes it, so `linux/arm/v6` and `linux/arm/v7` differ;
 * with [osVersion] (Windows) followed by ` (10.0.20348.2700)`.
 */
internal fun platformText(os: String, architecture: String, variant: String?, osVersion: String? = null): String =
    "$os/$architecture" + variant?.takeIf { it.isNotEmpty() }?.let { "/$it" }.orEmpty() +
        // Windows images name one os/architecture per OS build: the os.version tells them apart
        osVersion?.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()

/** The width the `COLUMNS` environment variable of [env] sets, `null` if it is unset or not a positive number. */
internal fun columnsWidth(env: (String) -> String?): Int? = env("COLUMNS")?.trim()?.toIntOrNull()?.takeIf { it > 0 }

/** The narrowest a column that is not kept whole gets, even when the others take all of the width. */
private const val MIN_SHARED_COLUMN_WIDTH = 6

/**
 * Content widths for the columns of a table [available] characters wide (cell padding excluded) whose content needs
 * [natural] characters each. The [whole] columns (short values such as a digest or a size) keep their full width; the
 * others share the rest max-min fairly, the [secondary] ones after all others: a column gets all it needs when that is
 * at most an equal share, so short values are not wrapped because another column has long ones.
 */
internal fun fitColumnWidths(natural: List<Int>, whole: Set<Int>, secondary: Set<Int>, available: Int): List<Int> {
    val widths = natural.toMutableList()

    /** Shares [width] among [columns], narrowest need first; returns what is left. */
    fun share(columns: List<Int>, width: Int): Int {
        var remaining = width
        columns.sortedBy { natural[it] }.forEachIndexed { n, i ->
            widths[i] = minOf(natural[i], (remaining / (columns.size - n)).coerceAtLeast(MIN_SHARED_COLUMN_WIDTH))
            remaining -= widths[i]
        }
        return remaining
    }

    val primary = natural.indices.filter { it !in whole && it !in secondary }
    val reserved = secondary.size * MIN_SHARED_COLUMN_WIDTH
    val left = share(primary, available - whole.sumOf { natural[it] } - reserved)
    share(secondary.toList(), left + reserved)
    return widths
}

private fun clean(text: String): String = sanitizeForTerminal(text)

// a label value with line breaks (an image description) reads as one paragraph, not with escaped \x0a
private fun Map<String, String>.cleaned(): Map<String, String> =
    entries.associate { (k, v) -> clean(k) to sanitizeForTerminal(v.trim(), whitespaceAsSpace = true).replace(SPACE_RUN, " ") }

private val SPACE_RUN = Regex(" {2,}")

/** A copy of this view with every string escaped by [sanitizeForTerminal]; attestation JSON is escaped per line later. */
private fun InspectViewData.sanitizedForTerminal(): InspectViewData = copy(
    repository = clean(repository),
    reference = clean(reference),
    digest = clean(digest),
    selectedManifestDigest = clean(selectedManifestDigest),
    mediaType = clean(mediaType),
    configDigest = clean(configDigest),
    architecture = clean(architecture),
    os = clean(os),
    variant = variant?.let(::clean),
    platformSelection = clean(platformSelection),
    created = clean(created),
    layers = layers.map { it.copy(digest = clean(it.digest), mediaType = clean(it.mediaType)) },
    history = history.map { it.copy(created = clean(it.created), command = clean(it.command)) },
    repoTags = repoTags.map(::clean),
    platforms = platforms.map { it.copy(platform = clean(it.platform), digest = clean(it.digest), mediaType = clean(it.mediaType)) },
    labels = labels.cleaned(),
    annotations = annotations.cleaned(),
    env = env.map(::clean),
    entrypoint = entrypoint.map(::clean),
    cmd = cmd.map(::clean),
    workingDir = workingDir?.let(::clean),
    user = user?.let(::clean),
    exposedPorts = exposedPorts.map(::clean),
    author = author?.let(::clean),
    volumes = volumes.map(::clean),
    stopSignal = stopSignal?.let(::clean),
    healthcheck = healthcheck.map(::clean),
    attestations = attestations.map {
        it.copy(
            kind = clean(it.kind),
            mediaType = clean(it.mediaType),
            predicateType = it.predicateType?.let(::clean),
            digest = clean(it.digest),
        )
    },
)

private fun TagRow.sanitizedForTerminal(): TagRow = copy(
    tag = clean(tag),
    digest = clean(digest),
    platforms = clean(platforms),
    created = clean(created),
    labels = labels.cleaned(),
    annotations = annotations.cleaned(),
    env = env.map(::clean),
    error = error?.let(::clean),
)

private fun CatalogRow.sanitizedForTerminal(): CatalogRow = copy(
    repository = clean(repository),
    sampleTags = sampleTags.map(::clean),
    latestDigest = clean(latestDigest),
    latestPlatforms = clean(latestPlatforms),
    latestCreated = clean(latestCreated),
)

private fun InspectViewData.ociMeta(key: String): String? =
    annotations[key]?.takeIf { it.isNotBlank() } ?: labels[key]?.takeIf { it.isNotBlank() }

internal fun classifyAttestation(predicateType: String?, mediaType: String?, artifactType: String?): String {
    val combined = listOfNotNull(predicateType, mediaType, artifactType).joinToString(" ").lowercase()
    return when {
        "spdx" in combined || "cyclonedx" in combined || "sbom" in combined || "syft" in combined -> "sbom"
        "provenance" in combined || "slsa.dev" in combined -> "provenance"
        "cache" in combined -> "cache"
        "sigstore" in combined || "cosign" in combined -> "signature"
        !predicateType.isNullOrBlank() -> predicateType.substringAfterLast('/').substringBefore('#').ifEmpty { "attestation" }
        else -> "attestation"
    }
}

/**
 * Makes untrusted text (registry metadata, tar entry names, symlink targets, history commands, config platform
 * fields) safe to write to a terminal or CI log: C0/C1 control characters and DEL are replaced with a visible `\xHH`
 * escape, so the text cannot carry ESC/CSI/OSC sequences (screen clearing, cursor moves, OSC 52 clipboard writes)
 * or start forged output lines.
 *
 * [keepTabs] keeps tabs and [keepNewlines] keeps line feeds (multi-line payloads). [whitespaceAsSpace] turns tab, CR
 * and LF into a single space instead (layer commands, e.g. BuildKit heredocs, shown on one line).
 */
internal fun sanitizeForTerminal(
    text: String,
    keepTabs: Boolean = false,
    keepNewlines: Boolean = false,
    whitespaceAsSpace: Boolean = false,
): String {
    fun isControl(c: Char): Boolean = when (c) {
        '\t' -> !keepTabs
        '\n' -> !keepNewlines
        else -> c < ' ' || c in '\u007f'..'\u009f'
    }
    if (text.none(::isControl)) return text
    return buildString(text.length + 8) {
        for (c in text) {
            when {
                !isControl(c) -> append(c)
                whitespaceAsSpace && (c == '\t' || c == '\n' || c == '\r') -> append(' ')
                else -> append("\\x").append("%02x".format(c.code))
            }
        }
    }
}

private val SEMVER_REGEX = Regex("""^v?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+.*)?$""")

internal fun sortTagsNewestFirst(tags: List<String>): List<String> = tags.sortedWith(
    Comparator { a, b ->
        if (a == b) return@Comparator 0
        if (a == "latest") return@Comparator -1
        if (b == "latest") return@Comparator 1
        val sa = SEMVER_REGEX.matchEntire(a)
        val sb = SEMVER_REGEX.matchEntire(b)
        when {
            sa != null && sb != null -> {
                val maj = (sb.groupValues[1].toLongOrNull() ?: 0L).compareTo(sa.groupValues[1].toLongOrNull() ?: 0L)
                if (maj != 0) return@Comparator maj
                val min = (sb.groupValues[2].toLongOrNull() ?: 0L).compareTo(sa.groupValues[2].toLongOrNull() ?: 0L)
                if (min != 0) return@Comparator min
                val pat = (sb.groupValues[3].toLongOrNull() ?: 0L).compareTo(sa.groupValues[3].toLongOrNull() ?: 0L)
                if (pat != 0) return@Comparator pat
                val preA = sa.groupValues[4]
                val preB = sb.groupValues[4]
                when {
                    preA.isEmpty() && preB.isNotEmpty() -> -1
                    preA.isNotEmpty() && preB.isEmpty() -> 1
                    else -> preB.compareTo(preA)
                }
            }

            sa != null -> -1

            sb != null -> 1

            else -> b.compareTo(a)
        }
    },
)

internal fun detectAppBuildStartIndex(history: List<HistoryRow>): Int? {
    if (history.size < 2) return null
    val firstBuildkit = history.indexOfFirst { "# buildkit" in it.command }
    if (firstBuildkit > 0) {
        val start = (firstBuildkit downTo 1).firstOrNull { idx ->
            val cmd = history[idx - 1].command
            val tsPrev = history[idx - 1].created
            val tsCur = history[idx].created
            tsPrev.isNotEmpty() && tsCur.isNotEmpty() && tsPrev != tsCur && "# buildkit" !in cmd
        }
        if (start != null) return start
        return firstBuildkit
    }
    val times = history.map { row -> runCatching { Instant.parse(row.created) }.getOrNull() }
    for (i in 1 until times.size) {
        val prev = times[i - 1]
        val cur = times[i]
        if (prev != null && cur != null && Duration.between(prev, cur).abs().toHours() >= 1) {
            return i
        }
    }
    return null
}
