package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextStyles.bold

/** Renders `kirc system config show`: file path, existence, and a table of all keys, effective values and sources. */
internal fun renderConfigShow(output: ConfigShowOutput, view: ReportView = ReportView()): String {
    view.section("Configuration")
    val status = if (output.exists) green("present") else gray("not created yet (using defaults)")
    view.keyValues(
        listOf(
            "File" to "${sanitizeForTerminal(output.path)}  $status",
        ),
    )
    view.section("Settings")
    view.table(
        listOf(
            TableColumn("Key", whole = true),
            TableColumn("Value"),
            TableColumn("Source", whole = true),
            TableColumn("Description", style = { gray(it) }),
        ),
        output.entries.map { entry ->
            val valueCell = if (entry.source == "config") bold(sanitizeForTerminal(entry.value)) else gray(sanitizeForTerminal(entry.value))
            val sourceCell = if (entry.source == "config") green(entry.source) else gray(entry.source)
            listOf(entry.key, valueCell, sourceCell, entry.description)
        },
    )
    return view.text()
}

/** Renders the receipt of `kirc system config set`, `unset`, and `init`. */
internal fun renderConfigWrite(output: ConfigWriteOutput, view: ReportView = ReportView()): String {
    val heading = when (output.action) {
        "set" -> "Configuration updated"
        "unset" -> "Configuration key removed"
        else -> "Configuration initialized"
    }
    view.section(heading)
    val rows = buildList {
        add("File" to sanitizeForTerminal(output.path))
        output.key?.let { add("Key" to bold(it)) }
        output.value?.let { add("Value" to green(sanitizeForTerminal(it))) }
    }
    view.keyValues(rows)
    return view.text()
}
