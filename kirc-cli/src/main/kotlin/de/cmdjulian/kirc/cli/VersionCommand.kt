package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import de.cmdjulian.kirc.KircVersion

internal class VersionCommand : CoreSuspendingCliktCommand(name = "version") {
    private val json: Boolean by option("--json", help = "Output JSON").flag()
    private val outputFormat: String by option("--output-format", help = "Output format (text, json)").choice("text", "json").default(
        "text",
    )

    override fun help(context: Context): String = "Print the kirc CLI version."

    override suspend fun run() {
        val isJson = json || outputFormat == "json" || globalConfig().json
        if (isJson) {
            println(CliJson.encodeToString(VersionOutput.serializer(), VersionOutput(CliVersion.VERSION, KircVersion.VERSION)))
        } else {
            println("kirc version ${CliVersion.VERSION}")
        }
    }
}
