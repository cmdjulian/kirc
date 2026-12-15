package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform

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
    private val platform by PlatformOptions(default = "all platforms")
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be created without modifying the registry").flag()
    private val destinationRaw: String by argument("DESTINATION", help = "Destination index reference")
    private val sourcesRaw: List<String> by argument("SOURCE", help = "Source image references").multiple(required = true)

    override fun help(context: Context): String =
        "Merge platform manifests into one OCI image index. Multi-platform sources contribute all their manifests " +
            "(or those of --platform); a platform may come from one source only."

    /**
     * The index entries [src] contributes: the platform manifests of an index with their own descriptors (and the
     * attestations of the kept ones), or the single image manifest it points to, filtered by [wanted] if not empty.
     */
    private suspend fun sourceEntries(client: SuspendingRegistryClient, src: ImageReference, wanted: List<Platform>): List<Descriptor> {
        fun selected(platform: Platform) = wanted.isEmpty() || platform.normalize() in wanted
        val root = client.manifest(src)
        val index = root.parsed as? ImageIndex
        if (index == null) {
            val image = client.images().resolve(src)
            return if (selected(image.platform)) listOf(image.descriptor) else emptyList()
        }
        val images = client.images().resolveAll(src).filter { selected(it.platform) }.map { image ->
            index.manifests.firstOrNull { it.digest == image.manifestDigest }?.copy(platform = image.platform) ?: image.descriptor
        }
        val kept = images.map { it.digest.toString() }.toSet()
        val attestations = index.manifests.filter { it.isAttestation && it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] in kept }
        return images + attestations
    }

    /**
     * Records that the platform of [entry] comes from [src] and returns whether [entry] is new. The same manifest from
     * two sources (for example two tags of one image) is kept once; two different manifests of one platform are a
     * usage error.
     */
    private fun claimPlatform(
        origins: MutableMap<Platform, Pair<ImageReference, Digest>>,
        entry: Descriptor,
        src: ImageReference,
    ): Boolean {
        if (entry.isAttestation) return true
        val key = entry.platform?.normalize() ?: return true
        val previous = origins.putIfAbsent(key, src to entry.digest) ?: return true
        if (previous.second == entry.digest) return false
        throw UsageError("platform ${key.format()} is in both ${previous.first} and $src")
    }

    override suspend fun run() {
        val dest = parseRef(destinationRaw.removePrefix("docker://"))
        val sources = sourcesRaw.map { parseRef(it.removePrefix("docker://")) }
        val wanted = platform.platforms.map { Platform.parseOrNull(it)?.normalize() ?: throw UsageError("invalid platform: $it") }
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
                createIndex(srcClient, destClient, dest, sources, wanted, isJson)
            }
        }
    }

    @Suppress("LongParameterList") // the clients, references and selected platforms of the command
    private suspend fun createIndex(
        srcClient: SuspendingRegistryClient,
        destClient: SuspendingRegistryClient,
        dest: ImageReference,
        sources: List<ImageReference>,
        wanted: List<Platform>,
        isJson: Boolean,
    ) {
        val descriptors = ArrayList<Descriptor>()
        val origins = HashMap<Platform, Pair<ImageReference, Digest>>()
        // an entry two sources share (an attestation of two tags of one image) is added once
        val added = HashSet<Digest>()
        for (src in sources) {
            for (entry in sourceEntries(srcClient, src, wanted)) {
                if (!claimPlatform(origins, entry, src) || !added.add(entry.digest)) continue
                if (src.repositoryRef != dest.repositoryRef) {
                    srcClient.images().copy(
                        src.withDigest(entry.digest),
                        dest.repositoryRef.withDigest(entry.digest),
                        destinationClient = destClient,
                    )
                }
                descriptors += entry
            }
        }
        if (descriptors.isEmpty()) throw UsageError("no source has a manifest for the selected platforms")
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
