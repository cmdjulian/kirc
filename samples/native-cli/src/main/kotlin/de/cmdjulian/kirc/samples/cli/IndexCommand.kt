package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.MediaTypes

internal class IndexCommand : CoreSuspendingCliktCommand(name = "index") {
    init {
        subcommands(IndexCreateCommand())
    }

    override fun help(context: Context): String = "Manage multi-platform image indexes."

    override suspend fun run() = Unit
}

private class IndexCreateCommand : CoreSuspendingCliktCommand(name = "create") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val destinationRaw: String by argument("DESTINATION", help = "Destination index reference")
    private val sourcesRaw: List<String> by argument("SOURCE", help = "Source image references").multiple(required = true)

    override fun help(context: Context): String = "Merge multiple platform manifests into one OCI image index."

    override suspend fun run() {
        val dest = parseRef(destinationRaw.removePrefix("docker://"))
        createClient(auth, tls.verifyTls).use { client ->
            val descriptors = ArrayList<Descriptor>()
            for (raw in sourcesRaw) {
                val src = parseRef(raw.removePrefix("docker://"))
                val resolved = client.images().resolve(src)
                if (src.repositoryRef != dest.repositoryRef) {
                    client.images().copy(src.withDigest(resolved.digest), dest.repositoryRef.withDigest(resolved.digest))
                }
                descriptors += Descriptor(
                    mediaType = resolved.manifest.parsed.mediaType ?: MediaTypes.OCI_MANIFEST,
                    digest = resolved.digest,
                    size = resolved.manifest.size.toLong(),
                    platform = resolved.platform,
                )
            }
            val indexBytes = ImageIndex(MediaTypes.OCI_INDEX, descriptors).encode()
            val pushed = client.putManifest(dest, indexBytes, MediaTypes.OCI_INDEX)
            println("$dest@${pushed.digest}")
        }
    }
}
