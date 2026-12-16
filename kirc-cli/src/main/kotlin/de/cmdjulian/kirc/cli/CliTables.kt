package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.BorderType
import com.github.ajalt.mordant.rendering.OverflowWrap
import com.github.ajalt.mordant.rendering.TextColors.blue
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.magenta
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.Whitespace
import com.github.ajalt.mordant.rendering.Widget
import com.github.ajalt.mordant.table.Borders
import com.github.ajalt.mordant.table.ColumnWidth
import com.github.ajalt.mordant.table.SectionBuilder
import com.github.ajalt.mordant.table.TableBuilder
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.time.Duration
import java.time.Instant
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

internal data class AttestationBlob(
    val kind: String,
    val mediaType: String,
    val predicateType: String?,
    val digest: String,
    val jsonContent: String?,
)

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
    val isAttestationOnly: Boolean = false,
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

@Serializable
internal data class TagRow(
    val tag: String,
    val digest: String,
    val platforms: String,
    val sizeBytes: Long?,
    val layerCount: Int?,
    val created: String,
    val labels: Map<String, String>,
    val annotations: Map<String, String>,
    val env: List<String>,
)

internal object CliTables {
    // a pipe or CI log has no size to detect; like other tools, follow COLUMNS there instead of Mordant's 79
    private val terminal = Terminal(nonInteractiveWidth = columnsWidth(System::getenv))

    /**
     * Rich rendering for `inspect`. Every registry-supplied string is passed through [sanitizeForTerminal] first:
     * Mordant strips 7-bit escape sequences but passes C1 controls (`\u009b` CSI), backspace and BEL to the terminal.
     */
    fun renderInspect(view: InspectViewData) {
        val data = view.sanitizedForTerminal()
        renderInspectSummary(data)

        if (!data.isAttestationOnly) {
            renderManifestTree(data)
            renderRuntimeConfig(data)
            renderLayersAndHistory(data)

            renderKeyValueTable("Labels (${data.labels.size})", data.labels)
            renderKeyValueTable("Annotations (${data.annotations.size})", data.annotations)

            val envPairs = data.env.associate { entry ->
                val eq = entry.indexOf('=')
                if (eq > 0) entry.substring(0, eq) to entry.substring(eq + 1) else entry to ""
            }
            renderKeyValueTable("Environment (${data.env.size})", envPairs)
        }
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
                    "Multi-platform Index (${data.platforms.size} entries)"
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
                row(gray("Size"), "${green(compressed)} (${data.totalSizeBytes} bytes, ${data.layers.size} layers)$uncompressed")
                if (data.repoTags.isNotEmpty()) {
                    val shown = data.repoTags.take(15).joinToString(", ")
                    val suffix = if (data.repoTags.size > 15) " ${gray("(+${data.repoTags.size - 15} more)")}" else ""
                    row(gray("Tags"), "$shown$suffix")
                }
            }
        }
        printSectionTitle("Image Details")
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
        val hasConfig = data.entrypoint.isNotEmpty() ||
            data.cmd.isNotEmpty() ||
            !data.workingDir.isNullOrEmpty() ||
            !data.user.isNullOrEmpty() ||
            data.exposedPorts.isNotEmpty()
        if (!hasConfig) return
        printSectionTitle("Runtime Config")
        printIndented(
            sectionTable {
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
                    if (!data.user.isNullOrEmpty()) row(gray("User"), data.user)
                    if (!data.workingDir.isNullOrEmpty()) row(gray("WorkingDir"), data.workingDir)
                    if (data.entrypoint.isNotEmpty()) row(gray("Entrypoint"), data.entrypoint.joinToString(" "))
                    if (data.cmd.isNotEmpty()) row(gray("Cmd"), data.cmd.joinToString(" "))
                    if (data.exposedPorts.isNotEmpty()) row(gray("ExposedPorts"), data.exposedPorts.joinToString(", "))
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
        emit("Kind: ${if (data.isIndex) "Multi-platform Index (${data.platforms.size} entries)" else "Single Image Manifest"}")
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
        if (!data.isAttestationOnly) {
            for (layer in data.layers) {
                val uncompressed = layer.uncompressedSizeBytes?.let { " uncompressed=$it" }.orEmpty()
                emit("Layer[${layer.index}]: ${layer.digest} ${layer.sizeBytes} ${layer.mediaType}$uncompressed")
            }
            for (h in data.history) {
                emit("History[${h.index}]: ${h.created} empty=${h.emptyLayer} ${h.command}")
            }
            for ((k, v) in data.labels) emit("Label: $k=$v")
            for ((k, v) in data.annotations) emit("Annotation: $k=$v")
            for (e in data.env) emit("Env: $e")
        }
        for (att in data.attestations) {
            emit("Attestation[${att.kind}]: ${att.digest} ${att.mediaType} ${att.predicateType.orEmpty()}".trim())
            if (att.jsonContent != null) {
                println(sanitizeForTerminal(att.jsonContent, keepTabs = true, keepNewlines = true))
            } else if (att.kind == "cache") {
                emit("(BuildKit cache data — non-JSON blob)")
            }
        }
    }

    /** Rich table for `ls <registry>`; registry-supplied names are passed through [sanitizeForTerminal]. */
    fun renderCatalogTable(registryName: String, catalogRows: List<CatalogRow>, wide: Boolean, totalRepos: Int) {
        val registry = sanitizeForTerminal(registryName)
        val rows = catalogRows.map { it.sanitizedForTerminal() }
        printSectionTitle("Repositories in $registry ($totalRepos)")
        val dash: (String) -> String = { if (it == "-") gray(it) else green(it) }
        val columns = if (wide) {
            listOf(
                TableColumn("#", whole = true, style = { gray(it) }),
                TableColumn("Repository", style = { cyan(it) }),
                TableColumn("Tags", whole = true, style = dash),
                TableColumn("Latest Digest", whole = true, style = { gray(it) }),
                TableColumn("Platforms"),
                TableColumn("Size", whole = true, style = dash),
                TableColumn("Created", style = { gray(it) }),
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
                    r.latestCreated.ifEmpty { "-" },
                    sample,
                )
            } else {
                listOf(r.index.toString(), r.repository, count, sample)
            }
        }
        val caption = if (rows.size <
            totalRepos
        ) {
            "Showing ${rows.size} of $totalRepos repositories (use --all or --limit to show more)"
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
        printSectionTitle("Tags in $repo ($totalTags)")
        val columns = listOf(
            TableColumn("Tag", style = { cyan(it) }),
            TableColumn("Digest", whole = true, style = { gray(it) }),
            TableColumn("Platforms"),
            TableColumn("Size", whole = true, style = { if (it == "-") gray(it) else green(it) }),
            TableColumn("Layers", whole = true),
            TableColumn("Created", style = { gray(it) }),
        )
        val cells = rows.map { r ->
            listOf(
                r.tag,
                r.digest.removePrefix("sha256:").take(12),
                r.platforms,
                r.sizeBytes?.let { ProgressRenderer.formatBytes(it) } ?: "-",
                r.layerCount?.toString() ?: "-",
                r.created.ifEmpty { "-" },
            )
        }
        val caption = if (rows.size < totalTags) "Showing ${rows.size} of $totalTags tags (use --all or --limit to show more)" else null
        printIndented(fittedTable(columns, cells, caption))
        if (wide) {
            for (r in rows) {
                if (r.labels.isEmpty() && r.annotations.isEmpty() && r.env.isEmpty()) continue
                printSectionTitle("Details for ${r.tag}")
                printIndented(
                    sectionTable {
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
        val layersSize = ProgressRenderer.formatBytes(data.layers.sumOf { it.sizeBytes })
        val cfgSize = ProgressRenderer.formatBytes(data.configSizeBytes)
        if (data.isIndex && data.platforms.isNotEmpty()) {
            terminal.println("  ${cyan(data.reference)} ${gray("(index ${data.digest} · ${data.platforms.size} entries)")}")
            val selectedIdx = data.platforms.indexOfFirst { it.digest == data.selectedManifestDigest }
            data.platforms.forEachIndexed { idx, p ->
                val isLast = idx == data.platforms.lastIndex
                val branch = if (isLast) "└──" else "├──"
                val childPrefix = if (isLast) "    " else "│   "
                val isSelected = idx == selectedIdx
                val marker = if (isSelected) green("▸ ") else "  "
                val badge = if (isSelected) "  ${green("[inspecting]")}" else ""
                val media = if (p.mediaType.isNotEmpty()) " · ${p.mediaType}" else ""
                terminal.println(
                    "  ${gray(branch)} $marker${bold(p.platform)} " +
                        "${gray("(manifest ${p.digest} · ${ProgressRenderer.formatBytes(p.sizeBytes)}$media)")}$badge",
                )
                if (isSelected) {
                    terminal.println("  ${gray("$childPrefix├──")} config ${gray("(${data.configDigest} · $cfgSize)")}")
                    terminal.println("  ${gray("$childPrefix└──")} layers ${gray("(${data.layers.size} · $layersSize)")}")
                }
            }
        } else {
            terminal.println(
                "  ${cyan(data.reference)} ${gray("(manifest ${data.digest} · ${data.os}/${data.architecture})")}  ${green(
                    "[inspecting]",
                )}",
            )
            terminal.println("  ${gray("├──")} config ${gray("(${data.configDigest} · $cfgSize)")}")
            terminal.println("  ${gray("└──")} layers ${gray("(${data.layers.size} · $layersSize)")}")
        }
    }

    private fun renderLayersAndHistory(data: InspectViewData) {
        if (data.layers.isEmpty() && data.history.isEmpty()) return
        val sumLayersBytes = data.layers.sumOf { it.sizeBytes }
        val totalLayersBytes = sumLayersBytes.coerceAtLeast(1L)
        val title = if (data.history.isNotEmpty()) {
            "Layers & Build History (${data.layers.size} layers · ${data.history.size} steps · ${ProgressRenderer.formatBytes(
                sumLayersBytes,
            )})"
        } else {
            "Layers (${data.layers.size} · ${ProgressRenderer.formatBytes(sumLayersBytes)})"
        }
        printSectionTitle(title)
        val barColors = listOf(cyan, green, yellow, magenta, blue)
        var layerIdx = 0
        var cumulativeBytes = 0L
        val emptyBar = gray("░".repeat(20))
        val appStartIdx = detectAppBuildStartIndex(data.history)

        printIndented(
            sectionTable {
                configureLayerHistoryColumns(appStartIdx != null)
                body {
                    data.history.forEachIndexed { stepIdx, h ->
                        val stageCell = if (stepIdx < (appStartIdx ?: 0)) gray("base") else cyan("app")
                        val createdCell = gray(formatHistoryTimestamp(h.created))
                        if (!h.emptyLayer && layerIdx < data.layers.size) {
                            val layer = data.layers[layerIdx]
                            row {
                                cellsFrom(
                                    layerRowCells(
                                        stepCell = if (appStartIdx != null) stageCell else null,
                                        stepLabel = gray(h.index.toString()),
                                        createdLabel = createdCell,
                                        layer = layer,
                                        cumulativeBytes = cumulativeBytes,
                                        totalLayersBytes = totalLayersBytes,
                                        color = barColors[layerIdx % barColors.size],
                                        command = h.command.ifEmpty { "-" },
                                    ),
                                )
                            }
                            cumulativeBytes += layer.sizeBytes
                            layerIdx++
                        } else {
                            val cells = buildList<Any> {
                                add(gray(h.index.toString()))
                                if (appStartIdx != null) add(stageCell)
                                add(createdCell)
                                add(gray("-"))
                                add(gray("-"))
                                add(gray("-"))
                                add(gray("-"))
                                add(emptyBar)
                                add(gray(h.command.ifEmpty { "-" }))
                            }
                            row { cellsFrom(cells) }
                        }
                    }
                    while (layerIdx < data.layers.size) {
                        val layer = data.layers[layerIdx]
                        row {
                            cellsFrom(
                                layerRowCells(
                                    stepCell = if (appStartIdx != null) gray("-") else null,
                                    stepLabel = gray("-"),
                                    createdLabel = gray("-"),
                                    layer = layer,
                                    cumulativeBytes = cumulativeBytes,
                                    totalLayersBytes = totalLayersBytes,
                                    color = barColors[layerIdx % barColors.size],
                                    command = gray("-"),
                                ),
                            )
                        }
                        cumulativeBytes += layer.sizeBytes
                        layerIdx++
                    }
                }
            },
        )
        if (appStartIdx != null) {
            terminal.println("  ${gray("note: Stage (base vs app) inferred heuristically from builder/timestamps")}")
        }
    }

    private fun TableBuilder.configureLayerHistoryColumns(hasStageColumn: Boolean) {
        val widths = if (hasStageColumn) {
            listOf(4, 5, 20, 5, 19, 10, 6, 20)
        } else {
            listOf(4, 20, 5, 19, 10, 6, 20)
        }
        widths.forEachIndexed { idx, w ->
            column(idx) {
                width = ColumnWidth.Fixed(w)
                whitespace = Whitespace.NOWRAP
            }
        }
        column(widths.size) {
            whitespace = Whitespace.NORMAL
            overflowWrap = OverflowWrap.BREAK_WORD
        }
        header {
            val headers = buildList {
                add(bold("Step"))
                if (hasStageColumn) add(bold("Stage"))
                add(bold("Created"))
                add(bold("Layer"))
                add(bold("Digest"))
                add(bold("Size"))
                add(bold("Share"))
                add(bold("Distribution"))
                add(bold("Command"))
            }
            row { cellsFrom(headers) }
        }
    }

    @Suppress("LongParameterList") // the cells of one table row, passed by name at both call sites
    private fun layerRowCells(
        stepCell: Any?,
        stepLabel: Any,
        createdLabel: Any,
        layer: LayerRow,
        cumulativeBytes: Long,
        totalLayersBytes: Long,
        color: TextStyle,
        command: Any,
    ): List<Any> {
        val pctText = String.format(Locale.US, "%5.1f%%", layer.sizeBytes * 100.0 / totalLayersBytes)
        val bar = renderWaterfallBar(cumulativeBytes, layer.sizeBytes, totalLayersBytes, color)
        return buildList {
            add(stepLabel)
            if (stepCell != null) add(stepCell)
            add(createdLabel)
            add(cyan("#${layer.index}"))
            add(gray("sha256:${layer.digest.removePrefix("sha256:").take(12)}"))
            add(green(ProgressRenderer.formatBytes(layer.sizeBytes)))
            add(pctText)
            add(bar)
            add(command)
        }
    }

    private fun formatHistoryTimestamp(raw: String): String {
        if (raw.isEmpty()) return "-"
        val parsed = runCatching { Instant.parse(raw) }.getOrNull() ?: return raw.take(20)
        return parsed.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString().replace('T', ' ')
    }

    private fun renderWaterfallBar(startBytes: Long, sizeBytes: Long, totalBytes: Long, color: TextStyle, width: Int = 20): String {
        val startCol = ((startBytes.toDouble() / totalBytes) * width).toInt().coerceIn(0, width - 1)
        val endCol = (((startBytes + sizeBytes).toDouble() / totalBytes) * width).toInt()
            .coerceIn(if (sizeBytes > 0) startCol + 1 else startCol, width)
        val prefix = gray("░".repeat(startCol))
        val fill = if (sizeBytes > 0) color("█".repeat((endCol - startCol).coerceAtLeast(1))) else ""
        val suffix = gray("░".repeat((width - endCol).coerceAtLeast(0)))
        return "$prefix$fill$suffix"
    }

    private fun printIndented(widget: Widget) {
        val scoped = Terminal(ansiLevel = terminal.terminalInfo.ansiLevel, width = contentWidth())
        for (line in scoped.render(widget).lines()) {
            val trimmed = line.trimEnd()
            terminal.println(if (trimmed.isEmpty()) "" else "  $trimmed")
        }
    }

    private fun printSectionTitle(title: String) {
        terminal.println()
        terminal.println()
        val lineWidth = (terminal.size.width - 6).coerceAtLeast(40)
        val prefix = "══ "
        val suffixLen = (lineWidth - prefix.length - title.length - 1).coerceAtLeast(4)
        terminal.println("${gray(prefix)}${bold(cyan(title))} ${gray("═".repeat(suffixLen))}")
    }

    /**
     * A [sectionTable] of [cells] (plain text, one list per row) whose columns fit the terminal: the [TableColumn.whole]
     * columns keep their full width, the others share the rest (see [fitColumnWidths]) and wrap, inside a word if needed.
     * Nothing is cut off or dropped, also not at the 80 columns of a pipe.
     */
    private fun fittedTable(columns: List<TableColumn>, cells: List<List<String>>, caption: String?): Widget {
        val natural = columns.mapIndexed { i, column -> maxOf(column.header.length, cells.maxOfOrNull { it[i].length } ?: 0) }
        val widths = fitColumnWidths(
            natural,
            whole = columns.indices.filter { columns[it].whole }.toSet(),
            secondary = columns.indices.filter { columns[it].secondary }.toSet(),
            available = contentWidth() - CELL_PADDING * columns.size,
        )
        return sectionTable {
            columns.forEachIndexed { i, column ->
                column(i) {
                    // fixed, each with its own priority: Mordant splits the width of a priority among its columns by
                    // float shares, which can move a character from one fixed column to another
                    width = ColumnWidth(priority = columns.size - i, width = widths[i])
                    if (column.whole) {
                        whitespace = Whitespace.NOWRAP
                    } else {
                        whitespace = Whitespace.NORMAL
                        overflowWrap = OverflowWrap.BREAK_WORD
                    }
                }
            }
            header { rowFrom(columns.map { bold(it.header) }) }
            body {
                for (row in cells) rowFrom(row.mapIndexed { i, text -> columns[i].style(text) })
            }
            if (caption != null) captionBottom(yellow(caption))
        }
    }

    private fun contentWidth(): Int = (terminal.size.width - 8).coerceAtLeast(40)

    private fun sectionTable(init: TableBuilder.() -> Unit) = table {
        borderType = BorderType.SQUARE
        tableBorders = Borders.NONE
        cellBorders = Borders.NONE
        borderStyle = gray
        init()
        header {
            cellBorders = Borders.BOTTOM
        }
    }

    private fun renderKeyValueTable(title: String, entries: Map<String, String>) {
        printSectionTitle(title)
        if (entries.isEmpty()) {
            terminal.println("  ${gray("(none)")}")
            return
        }
        printIndented(
            sectionTable {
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

    private fun renderAttestations(attestations: List<AttestationBlob>) {
        if (attestations.isEmpty()) return
        printSectionTitle("Attestations & SBOM (${attestations.size})")
        attestations.forEachIndexed { idx, att ->
            if (idx > 0) terminal.println()
            val pred = att.predicateType?.let { " · $it" }.orEmpty()
            terminal.println("  ${bold(cyan(att.kind))} ${gray("(${att.digest} · ${att.mediaType}$pred)")}")
            when {
                att.jsonContent != null -> {
                    val formatted = formatJsonForDisplay(att.jsonContent)
                    for (line in formatted.lineSequence()) {
                        terminal.println("    ${sanitizeForTerminal(line, keepTabs = true)}")
                    }
                }

                att.kind == "cache" -> terminal.println("    ${gray("(BuildKit cache data — non-JSON blob)")}")

                else -> terminal.println("    ${gray("(non-JSON attestation payload)")}")
            }
        }
    }
}

/** A platform as `os/architecture[/variant]`, the way `--platform` takes it, so `linux/arm/v6` and `linux/arm/v7` differ. */
internal fun platformText(os: String, architecture: String, variant: String?): String =
    "$os/$architecture" + variant?.takeIf { it.isNotEmpty() }?.let { "/$it" }.orEmpty()

/** The width the `COLUMNS` environment variable of [env] sets, `null` if it is unset or not a positive number. */
internal fun columnsWidth(env: (String) -> String?): Int? = env("COLUMNS")?.trim()?.toIntOrNull()?.takeIf { it > 0 }

/**
 * A column of a [CliTables] table: its [header], the [style] of its cells, and how it gets its width: a [whole] column
 * keeps its full width, a [secondary] one (a list such as sample tags) gets what the other columns leave.
 */
private class TableColumn(
    val header: String,
    val whole: Boolean = false,
    val secondary: Boolean = false,
    val style: (String) -> String = { it },
)

/** The left and right padding of a table cell, which Mordant adds to a fixed column width. */
private const val CELL_PADDING = 2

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

private fun Map<String, String>.cleaned(): Map<String, String> = entries.associate { (k, v) -> clean(k) to clean(v) }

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

private fun formatJsonForDisplay(raw: String): String = runCatching {
    val element = CliJson.parseToJsonElement(raw)
    CliJson.encodeToString(JsonElement.serializer(), element)
}.getOrDefault(raw)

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
