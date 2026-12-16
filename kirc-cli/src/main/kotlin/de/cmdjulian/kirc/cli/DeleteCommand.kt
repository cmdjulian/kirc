package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.DeleteRequest
import de.cmdjulian.kirc.cli.service.deleteImage

internal class DeleteCommand : CoreSuspendingCliktCommand(name = "delete") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be deleted without deleting").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to delete")

    override fun help(context: Context): String = "Delete an image from a registry or the Docker daemon."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (unprefixed defaults to registry):
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
    """.trimMargin()

    override suspend fun run() {
        val isJson = json || globalConfig().json
        val request = DeleteRequest(targetRaw, registryAccess(auth, tls), dryRun)
        val receipt = progressView(silent = isJson, report = dryRun).track { usageErrors { deleteImage(request, progress = it) } }
        when {
            isJson -> println(CliJson.encodeToString(DeleteOutput.serializer(), receipt))
            receipt.dryRun -> println("DRY-RUN: would delete ${receipt.target} (${receipt.transport})")
        }
    }
}
