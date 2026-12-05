package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import de.cmdjulian.kirc.KircVersion

internal class VersionCommand : CoreSuspendingCliktCommand(name = "version") {
    private val outputFormat: String by option("--output-format", help = "Output format (text, json)").choice("text", "json").default(
        "text",
    )

    override fun help(context: Context): String = "Print the kirc CLI version."

    override suspend fun run() {
        if (outputFormat == "json") {
            println(CliJson.encodeToString(VersionOutput.serializer(), VersionOutput(KircVersion.VERSION, KircVersion.VERSION)))
        } else {
            println("kirc version ${KircVersion.VERSION}")
        }
    }
}
