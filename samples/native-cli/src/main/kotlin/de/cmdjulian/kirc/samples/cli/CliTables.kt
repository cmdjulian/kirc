package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.mordant.rendering.BorderType
import com.github.ajalt.mordant.rendering.TextColors.cyan
import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.table.Borders
import com.github.ajalt.mordant.table.table
import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.widgets.Panel
import com.github.ajalt.mordant.widgets.Text

internal data class PlatformRow(val platform: String, val digest: String, val sizeBytes: Long, val mediaType: String)

internal data class LayerRow(val index: Int, val digest: String, val mediaType: String, val sizeBytes: Long)

internal data class InspectViewData(
    val repository: String,
    val reference: String,
    val digest: String,
    val mediaType: String,
    val architecture: String,
    val os: String,
    val created: String,
    val totalSizeBytes: Long,
    val layers: List<LayerRow>,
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
            body {
                row(gray("Repository"), bold(data.repository))
                row(gray("Reference"), cyan(data.reference))
                row(gray("Digest"), data.digest)
                row(gray("Media Type"), data.mediaType)
                row(gray("Platform"), "${data.os}/${data.architecture}")
                if (data.created.isNotEmpty()) {
                    row(gray("Created"), data.created)
                }
                row(
                    gray("Size"),
                    "${green(ProgressRenderer.formatBytes(data.totalSizeBytes))} (${data.totalSizeBytes} bytes, ${data.layers.size} layers)",
                )
                if (data.repoTags.isNotEmpty()) {
                    row(gray("Tags"), data.repoTags.joinToString(", "))
                }
            }
        }
        terminal.println(
            Panel(
                content = summary,
                title = Text(bold(cyan("Image Details"))),
                borderType = BorderType.ROUNDED,
            ),
        )

        if (data.platforms.isNotEmpty()) {
            terminal.println(
                table {
                    borderType = BorderType.ROUNDED
                    header {
                        row(bold("Platform"), bold("Digest"), bold("Size"), bold("Media Type"))
                    }
                    body {
                        for (p in data.platforms) {
                            row(cyan(p.platform), p.digest, ProgressRenderer.formatBytes(p.sizeBytes), gray(p.mediaType))
                        }
                    }
                    captionTop(bold("Platforms (${data.platforms.size})"))
                },
            )
        }

        val hasConfig = data.entrypoint.isNotEmpty() ||
            data.cmd.isNotEmpty() ||
            !data.workingDir.isNullOrEmpty() ||
            !data.user.isNullOrEmpty() ||
            data.exposedPorts.isNotEmpty()
        if (hasConfig) {
            terminal.println(
                table {
                    borderType = BorderType.ROUNDED
                    header {
                        row(bold("Config Field"), bold("Value"))
                    }
                    body {
                        if (data.user != null && data.user.isNotEmpty()) row(gray("User"), data.user)
                        if (data.workingDir != null && data.workingDir.isNotEmpty()) row(gray("WorkingDir"), data.workingDir)
                        if (data.entrypoint.isNotEmpty()) row(gray("Entrypoint"), data.entrypoint.joinToString(" "))
                        if (data.cmd.isNotEmpty()) row(gray("Cmd"), data.cmd.joinToString(" "))
                        if (data.exposedPorts.isNotEmpty()) row(gray("ExposedPorts"), data.exposedPorts.joinToString(", "))
                    }
                    captionTop(bold("Runtime Config"))
                },
            )
        }

        if (data.layers.isNotEmpty()) {
            terminal.println(
                table {
                    borderType = BorderType.ROUNDED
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
                    captionTop(bold("Layers (${data.layers.size})"))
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
        println("Platform: ${data.os}/${data.architecture}")
        println("Created: ${data.created}")
        println("Size: ${data.totalSizeBytes}")
        println("Layers: ${data.layers.size}")
        for (layer in data.layers) {
            println("Layer[${layer.index}]: ${layer.digest} ${layer.sizeBytes} ${layer.mediaType}")
        }
        for ((k, v) in data.labels) println("Label: $k=$v")
        for ((k, v) in data.annotations) println("Annotation: $k=$v")
        for (e in data.env) println("Env: $e")
    }

    fun renderCatalogTable(registry: String, repos: List<String>) {
        terminal.println(
            table {
                borderType = BorderType.ROUNDED
                header {
                    row(bold("#"), bold("Repository"))
                }
                body {
                    repos.forEachIndexed { idx, repo ->
                        row(gray((idx + 1).toString()), cyan(repo))
                    }
                }
                captionTop(bold("Repositories in $registry (${repos.size})"))
            },
        )
    }

    fun renderTagsTable(repo: String, rows: List<TagRow>, wide: Boolean, totalTags: Int) {
        terminal.println(
            table {
                borderType = BorderType.ROUNDED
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
                captionTop(bold("Tags in $repo"))
                if (rows.size < totalTags) {
                    captionBottom(yellow("Showing ${rows.size} of $totalTags tags (use --all or --limit to show more)"))
                }
            },
        )
        if (wide) {
            for (r in rows) {
                if (r.labels.isEmpty() && r.annotations.isEmpty() && r.env.isEmpty()) continue
                val detailTable = table {
                    borderType = BorderType.ROUNDED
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
                    captionTop(bold("Details for ${r.tag}"))
                }
                terminal.println(detailTable)
            }
        }
    }

    private fun renderKeyValueTable(title: String, entries: Map<String, String>) {
        if (entries.isEmpty()) return
        terminal.println(
            table {
                borderType = BorderType.ROUNDED
                header {
                    row(bold("Key"), bold("Value"))
                }
                body {
                    for ((k, v) in entries.toSortedMap()) {
                        row(cyan(k), v)
                    }
                }
                captionTop(bold(title))
            },
        )
    }
}
