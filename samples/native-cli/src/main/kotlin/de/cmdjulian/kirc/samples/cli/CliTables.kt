package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.mordant.rendering.BorderType
import com.github.ajalt.mordant.rendering.OverflowWrap
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.Whitespace
import com.github.ajalt.mordant.table.Borders
import com.github.ajalt.mordant.table.ColumnWidth
import com.github.ajalt.mordant.table.TableBuilder
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Panel
import com.github.ajalt.mordant.widgets.Text

internal data class PlatformRow(val platform: String, val digest: String, val sizeBytes: Long, val mediaType: String)

internal data class LayerRow(val index: Int, val digest: String, val mediaType: String, val sizeBytes: Long)

internal data class HistoryRow(val index: Int, val created: String, val emptyLayer: Boolean, val command: String)

internal data class InspectViewData(
    val repository: String,
    val reference: String,
    val digest: String,
    val mediaType: String,
    val architecture: String,
    val os: String,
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
)

internal data class CatalogRow(val index: Int, val repository: String, val tagCount: Int?, val sampleTags: List<String>)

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
    private val terminal = Terminal()

    fun renderInspect(data: InspectViewData) {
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
                row(gray("Repository"), bold(data.repository))
                row(gray("Reference"), cyan(data.reference))
                row(gray("Digest"), data.digest)
                row(gray("Media Type"), data.mediaType)
                row(gray("Platform"), "${data.os}/${data.architecture} ${gray("(${data.platformSelection})")}")
                if (data.created.isNotEmpty()) {
                    row(gray("Created"), data.created)
                }
                row(
                    gray("Size"),
                    "${green(ProgressRenderer.formatBytes(data.totalSizeBytes))} (${data.totalSizeBytes} bytes, ${data.layers.size} layers)",
                )
                if (data.repoTags.isNotEmpty()) {
                    val shown = data.repoTags.take(15).joinToString(", ")
                    val suffix = if (data.repoTags.size > 15) " ${gray("(+${data.repoTags.size - 15} more)")}" else ""
                    row(gray("Tags"), "$shown$suffix")
                }
            }
        }
        terminal.println(
            Panel(
                content = summary,
                title = Text(bold(cyan("Image Details"))),
                borderType = BorderType.ROUNDED,
                expand = true,
            ),
        )

        if (data.platforms.isNotEmpty()) {
            printSectionTitle("Platforms (${data.platforms.size})")
            terminal.println(
                sectionTable {
                    header {
                        row(bold("Platform"), bold("Digest"), bold("Size"), bold("Media Type"))
                    }
                    body {
                        for (p in data.platforms) {
                            row(cyan(p.platform), p.digest, ProgressRenderer.formatBytes(p.sizeBytes), gray(p.mediaType))
                        }
                    }
                },
            )
        }

        val hasConfig = data.entrypoint.isNotEmpty() ||
            data.cmd.isNotEmpty() ||
            !data.workingDir.isNullOrEmpty() ||
            !data.user.isNullOrEmpty() ||
            data.exposedPorts.isNotEmpty()
        if (hasConfig) {
            printSectionTitle("Runtime Config")
            terminal.println(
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

        if (data.layers.isNotEmpty()) {
            printSectionTitle("Layers (${data.layers.size})")
            terminal.println(
                sectionTable {
                    header {
                        row(bold("#"), bold("Digest"), bold("Media Type"), bold("Size"))
                    }
                    body {
                        for (layer in data.layers) {
                            row(
                                gray(layer.index.toString()),
                                layer.digest,
                                gray(layer.mediaType),
                                green(ProgressRenderer.formatBytes(layer.sizeBytes)),
                            )
                        }
                    }
                },
            )
        }

        if (data.history.isNotEmpty()) {
            printSectionTitle("History (${data.history.size})")
            terminal.println(
                sectionTable {
                    column(0) { whitespace = Whitespace.NOWRAP }
                    column(1) { whitespace = Whitespace.NOWRAP }
                    column(2) { whitespace = Whitespace.NOWRAP }
                    column(3) {
                        whitespace = Whitespace.NORMAL
                        overflowWrap = OverflowWrap.BREAK_WORD
                    }
                    header {
                        row(bold("#"), bold("Created"), bold("Layer"), bold("Command"))
                    }
                    body {
                        for (h in data.history) {
                            val layerLabel = if (h.emptyLayer) gray("empty") else green("yes")
                            row(
                                gray(h.index.toString()),
                                gray(h.created.ifEmpty { "-" }),
                                layerLabel,
                                h.command.ifEmpty { "-" },
                            )
                        }
                    }
                },
            )
        }

        renderKeyValueTable("Labels (${data.labels.size})", data.labels)
        renderKeyValueTable("Annotations (${data.annotations.size})", data.annotations)

        if (data.env.isNotEmpty()) {
            val envPairs = data.env.associate { entry ->
                val eq = entry.indexOf('=')
                if (eq > 0) entry.substring(0, eq) to entry.substring(eq + 1) else entry to ""
            }
            renderKeyValueTable("Environment (${data.env.size})", envPairs)
        }
    }

    fun renderInspectPlain(data: InspectViewData) {
        println("Repository: ${data.repository}")
        println("Reference: ${data.reference}")
        println("Digest: ${data.digest}")
        println("Platform: ${data.os}/${data.architecture} (${data.platformSelection})")
        println("Created: ${data.created}")
        println("Size: ${data.totalSizeBytes}")
        println("Layers: ${data.layers.size}")
        for (layer in data.layers) {
            println("Layer[${layer.index}]: ${layer.digest} ${layer.sizeBytes} ${layer.mediaType}")
        }
        for (h in data.history) {
            println("History[${h.index}]: ${h.created} empty=${h.emptyLayer} ${h.command}")
        }
        for ((k, v) in data.labels) println("Label: $k=$v")
        for ((k, v) in data.annotations) println("Annotation: $k=$v")
        for (e in data.env) println("Env: $e")
    }

    fun renderCatalogTable(registry: String, rows: List<CatalogRow>, totalRepos: Int) {
        printSectionTitle("Repositories in $registry ($totalRepos)")
        terminal.println(
            sectionTable {
                header {
                    row(bold("#"), bold("Repository"), bold("Tags"), bold("Sample Tags"))
                }
                body {
                    for (r in rows) {
                        val countText = r.tagCount?.let { green(it.toString()) } ?: gray("-")
                        val sampleText = if (r.sampleTags.isEmpty()) gray("-") else r.sampleTags.joinToString(", ")
                        row(gray(r.index.toString()), cyan(r.repository), countText, sampleText)
                    }
                }
                if (rows.size < totalRepos) {
                    captionBottom(yellow("Showing ${rows.size} of $totalRepos repositories (use --all or --limit to show more)"))
                }
            },
        )
    }

    fun renderTagsTable(repo: String, rows: List<TagRow>, wide: Boolean, totalTags: Int) {
        printSectionTitle("Tags in $repo ($totalTags)")
        terminal.println(
            sectionTable {
                header {
                    row(bold("Tag"), bold("Digest"), bold("Platforms"), bold("Size"), bold("Layers"), bold("Created"))
                }
                body {
                    for (r in rows) {
                        val sizeText = r.sizeBytes?.let { green(ProgressRenderer.formatBytes(it)) } ?: gray("-")
                        val layersText = r.layerCount?.toString() ?: "-"
                        val shortDigest = r.digest.removePrefix("sha256:").take(12)
                        row(
                            cyan(r.tag),
                            gray(shortDigest),
                            r.platforms,
                            sizeText,
                            layersText,
                            gray(r.created.ifEmpty { "-" }),
                        )
                    }
                }
                if (rows.size < totalTags) {
                    captionBottom(yellow("Showing ${rows.size} of $totalTags tags (use --all or --limit to show more)"))
                }
            },
        )
        if (wide) {
            for (r in rows) {
                if (r.labels.isEmpty() && r.annotations.isEmpty() && r.env.isEmpty()) continue
                printSectionTitle("Details for ${r.tag}")
                terminal.println(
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
    }

    private fun printSectionTitle(title: String) {
        terminal.println()
        terminal.println(bold(title))
    }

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
        if (entries.isEmpty()) return
        printSectionTitle(title)
        terminal.println(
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
}
