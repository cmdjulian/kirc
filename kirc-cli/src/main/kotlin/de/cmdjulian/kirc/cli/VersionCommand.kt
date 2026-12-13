package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyles.bold
import com.github.ajalt.mordant.rendering.TextStyles.dim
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
            return
        }

        val term = currentContext.terminal
        if (!term.terminalInfo.outputInteractive) {
            println("kirc version ${CliVersion.VERSION}")
            return
        }

        term.println(renderVersionBanner(CliVersion.VERSION, detectRuntimeInfo()))
    }
}

internal fun detectRuntimeInfo(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    val arch = System.getProperty("os.arch").orEmpty()
    val isNative = System.getProperty("org.graalvm.nativeimage.imagecode") != null
    val javaVersion = System.getProperty("java.version").orEmpty()
    val vendorVersion = System.getProperty("java.vendor.version")?.takeIf { it.isNotBlank() }
    val kind = if (isNative) "GraalVM Native" else "JVM"
    val details = listOfNotNull(
        javaVersion.takeIf { it.isNotBlank() },
        vendorVersion,
        listOf(os, arch).filter { it.isNotBlank() }.joinToString("/").takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    return if (details.isNotEmpty()) "$kind ($details)" else kind
}

internal fun renderVersionBanner(version: String, runtime: String): String {
    val fireColors = listOf(
        TextColors.rgb("#FFD166"),
        TextColors.rgb("#FFA62B"),
        TextColors.rgb("#FF7B00"),
        TextColors.rgb("#FF5400"),
        TextColors.rgb("#E63946"),
        TextColors.rgb("#C1121F"),
    )
    val logoLines = listOf(
        "  ██╗  ██╗██╗██████╗  ██████╗",
        "  ██║ ██╔╝██║██╔══██╗██╔════╝",
        "  █████╔╝ ██║██████╔╝██║",
        "  ██╔═██╗ ██║██╔══██╗██║",
        "  ██║  ██╗██║██║  ██║╚██████╗",
        "  ╚═╝  ╚═╝╚═╝╚═╝  ╚═╝ ╚═════╝",
    )
    val labelColor = TextColors.rgb("#FFA62B")
    val valueStyle = bold
    val logo = logoLines.mapIndexed { idx, line -> (bold + fireColors[idx])(line) }.joinToString("\n")
    val rows = listOf(
        "  ${(bold + labelColor)("Version")}   ${valueStyle(version)}",
        "  ${(bold + labelColor)("Runtime")}   ${dim(runtime)}",
        "  ${(bold + labelColor)("Specs")}     ${dim("OCI Distribution 1.1 · Docker Schema 2")}",
    ).joinToString("\n")
    return "\n$logo\n\n$rows\n"
}
