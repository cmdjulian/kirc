package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Tag

internal class TagCommand : CoreSuspendingCliktCommand(name = "tag") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be tagged without modifying the registry").flag()
    private val imageRaw: String by argument("IMAGE", help = "Source image reference")
    private val newTagRaw: String by argument("NEW_TAG", help = "New tag name")

    override fun help(context: Context): String = "Add a tag to an existing remote image without re-uploading blobs."

    override suspend fun run() {
        val src = parseRef(imageRaw.removePrefix("docker://"))

        @Suppress("SwallowedException")
        val newTag = try {
            Tag(newTagRaw)
        } catch (e: IllegalArgumentException) {
            throw UsageError("invalid tag $newTagRaw: ${e.message}")
        }
        // without the source digest: the destination names the new tag, its digest is printed once after the push
        val dest = ImageReference(src.registry, src.repository, newTag)
        val isJson = json || globalConfig().json
        if (dryRun) {
            if (isJson) {
                println(CliJson.encodeToString(TagOutput.serializer(), TagOutput(src.toString(), dest.toString(), dryRun = true)))
            } else {
                println("DRY-RUN: would tag $src as $dest")
            }
            return
        }
        createClient(auth, tls, listOf(src.registry)).use { client ->
            val manifest = client.manifest(src)
            val pushed = client.putManifest(dest, manifest)
            if (isJson) {
                println(
                    CliJson.encodeToString(
                        TagOutput.serializer(),
                        TagOutput(src.toString(), dest.toString(), pushed.digest.toString(), dryRun = false),
                    ),
                )
            } else {
                println("$dest@${pushed.digest}")
            }
        }
    }
}
