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
    private val dryRun: Boolean by option(
        "--dry-run",
        help = "Resolve the image and print what would be deleted (with the other tags of its digest) without deleting",
    ).flag()
    private val allTags: Boolean by option(
        "--all-tags",
        help = "When the registry deletes by digest only: also delete the other tags pointing to the same manifest",
    ).flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to delete")

    override fun help(context: Context): String = "Delete an image from a registry or the Docker daemon."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (unprefixed defaults to registry):
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
        |
        |A tag is deleted as a tag: other tags of the same image stay. A registry that deletes manifests by digest only
        |would delete those too, so then the delete is refused while other tags point to the image, unless --all-tags.
    """.trimMargin()

    override suspend fun run() {
        val isJson = json || globalConfig().json
        val request = DeleteRequest(targetRaw, registryAccess(auth, tls), dryRun, allTags)
        val receipt = progressView(silent = isJson, report = dryRun).track { usageErrors { deleteImage(request, progress = it) } }
        when {
            isJson -> println(CliJson.encodeToString(DeleteOutput.serializer(), receipt))
            receipt.dryRun -> println("DRY-RUN: " + sanitizeForTerminal(deleteSummary(receipt)))
            else -> println(sanitizeForTerminal(deleteSummary(receipt)))
        }
    }
}

/** The one-line summary of a delete receipt (the CLI line and the MCP summary): what went or would go, and what stays. */
internal fun deleteSummary(receipt: DeleteOutput): String = buildString {
    append(if (receipt.dryRun) "would delete " else "deleted ")
    append(receipt.target)
    receipt.digest?.takeIf { it !in receipt.target }?.let { append(" (").append(it).append(")") }
    if (receipt.transport != "docker") append(" (").append(receipt.transport).append(")")
    val others = receipt.otherTags
    when {
        receipt.method == "digest" && receipt.deletedTags.isNotEmpty() ->
            append("; with its tags ").append(receipt.deletedTags.joinToString())

        receipt.method == "tag" && others.isNotEmpty() && receipt.dryRun ->
            append("; other tags of the digest: ").append(others.joinToString())
                .append(" (they stay where the registry deletes tags; otherwise the delete is refused without --all-tags)")
    }
}
