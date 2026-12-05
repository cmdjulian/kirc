package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import de.cmdjulian.kirc.model.Tag

internal class TagCommand : CoreSuspendingCliktCommand(name = "tag") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val imageRaw: String by argument("IMAGE", help = "Source image reference")
    private val newTagRaw: String by argument("NEW_TAG", help = "New tag name")

    override fun help(context: Context): String = "Add a tag to an existing remote image without re-uploading blobs."

    override suspend fun run() {
        val src = parseRef(imageRaw.removePrefix("docker://"))
        val newTag = try {
            Tag(newTagRaw)
        } catch (e: IllegalArgumentException) {
            throw UsageError("invalid tag $newTagRaw: ${e.message}")
        }
        val dest = src.withTag(newTag)
        createClient(auth, tls.verifyTls).use { client ->
            val manifest = client.manifest(src)
            val pushed = client.putManifest(dest, manifest)
            println("$dest@${pushed.digest}")
        }
    }
}
