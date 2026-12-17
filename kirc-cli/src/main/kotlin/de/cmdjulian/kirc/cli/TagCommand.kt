package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.TagRequest
import de.cmdjulian.kirc.cli.service.tagImage

internal class TagCommand : CoreSuspendingCliktCommand(name = "tag") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    init {
        registerQuietOption()
    }

    private val dryRun: Boolean by option("--dry-run", help = "Print what would be tagged without modifying the registry").flag()
    private val imageRaw: String by argument("IMAGE", help = "Source image reference")
    private val newTagRaw: String by argument("NEW_TAG", help = "New tag name")

    override fun help(context: Context): String = "Tag an existing image without re-uploading it."

    override suspend fun run() {
        val config = loadConfig()
        val isJson = json || globalConfig().json
        val request = TagRequest(imageRaw, newTagRaw, registryAccess(auth, tls, config), dryRun)
        val receipt = progressView(silent = isJson).track { usageErrors { tagImage(request, it) } }
        when {
            isJson -> println(CliJson.encodeToString(TagOutput.serializer(), receipt))
            receipt.dryRun -> println("DRY-RUN: would tag ${receipt.source} (${receipt.digest}) as ${receipt.destination}")
            !globalConfig().quiet -> println("${receipt.destination}@${receipt.digest}")
        }
    }
}
