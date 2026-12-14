package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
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
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val tls by TlsOptions()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be created without modifying the registry").flag()
    private val destinationRaw: String by argument("DESTINATION", help = "Destination index reference")
    private val sourcesRaw: List<String> by argument("SOURCE", help = "Source image references").multiple(required = true)

    override fun help(context: Context): String = "Merge multiple platform manifests into one OCI image index."

    override suspend fun run() {
        val dest = parseRef(destinationRaw.removePrefix("docker://"))
        val sources = sourcesRaw.map { parseRef(it.removePrefix("docker://")) }
        val isJson = json || globalConfig().json
        if (dryRun) {
            if (isJson) {
                println(
                    CliJson.encodeToString(
                        IndexCreateOutput.serializer(),
                        IndexCreateOutput(
                            destination = dest.toString(),
                            sources = sources.map { it.toString() },
                            manifestsCount = sources.size,
                            dryRun = true,
                        ),
                    ),
                )
            } else {
                println("DRY-RUN: would create index $dest from ${sources.joinToString(", ")}")
            }
            return
        }
        val registries = (sources + dest).map { it.registry }.toSet()
        val credentials = SourceDestinationAuth(auth, srcAuth, destAuth)
        val sourceCredentials = credentials.source(sources.map { it.registry }, dest.registry)
        registryClient(sourceCredentials, tls.insecure, registries).use { srcClient ->
            registryClient(credentials.destination(dest.registry), tls.insecure, registries).use { destClient ->
                createIndex(srcClient, destClient, dest, sources, isJson)
            }
        }
    }

    private suspend fun createIndex(
        srcClient: SuspendingRegistryClient,
        destClient: SuspendingRegistryClient,
        dest: ImageReference,
        sources: List<ImageReference>,
        isJson: Boolean,
    ) {
        val descriptors = ArrayList<Descriptor>()
        for (src in sources) {
            val resolved = srcClient.images().resolve(src)
            if (src.repositoryRef != dest.repositoryRef) {
                srcClient.images().copy(
                    src.withDigest(resolved.digest),
                    dest.repositoryRef.withDigest(resolved.digest),
                    destinationClient = destClient,
                )
            }
            descriptors += Descriptor(
                mediaType = resolved.manifest.parsed.mediaType ?: MediaTypes.OCI_MANIFEST,
                digest = resolved.digest,
                size = resolved.manifest.size.toLong(),
                platform = resolved.platform,
            )
        }
        val indexBytes = ImageIndex(MediaTypes.OCI_INDEX, descriptors).encode()
        val pushed = destClient.putManifest(dest, indexBytes, MediaTypes.OCI_INDEX)
        if (isJson) {
            println(
                CliJson.encodeToString(
                    IndexCreateOutput.serializer(),
                    IndexCreateOutput(
                        destination = dest.toString(),
                        sources = sources.map { it.toString() },
                        digest = pushed.digest.toString(),
                        manifestsCount = descriptors.size,
                        dryRun = false,
                    ),
                ),
            )
        } else {
            println("$dest@${pushed.digest}")
        }
    }
}
