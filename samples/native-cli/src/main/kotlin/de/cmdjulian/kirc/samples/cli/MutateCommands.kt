package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RootFs
import de.cmdjulian.kirc.model.Tag
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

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

internal class MutateCommand : CoreSuspendingCliktCommand(name = "mutate") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions()
    private val labels: List<String> by option("-l", "--label", help = "Set label KEY=VALUE (repeatable)").multiple()
    private val envs: List<String> by option("-e", "--env", help = "Set env VAR=VALUE (repeatable)").multiple()
    private val annotations: List<String> by option("--annotation", help = "Set manifest annotation KEY=VALUE (repeatable)").multiple()
    private val entrypoint: String? by option("--entrypoint", help = "Set container entrypoint (comma-separated)")
    private val cmd: String? by option("--cmd", help = "Set container cmd (comma-separated)")
    private val appendLayers: List<Path> by option("--append", help = "Append a tar/tar.gz layer file (repeatable)").path(
        mustExist = true,
        canBeDir = false,
    ).multiple()
    private val attachFile: Path? by option("--attach", help = "Attach a file as an OCI 1.1 referrer artifact").path(
        mustExist = true,
        canBeDir = false,
    )
    private val artifactType: String by option(
        "--artifact-type",
        help = "Artifact media type for --attach",
    ).default("application/vnd.oci.artifact.v1")
    private val tag: String? by option("-t", "--tag", help = "Destination reference (defaults to overwriting IMAGE)")
    private val imageRaw: String by argument("IMAGE", help = "Source image reference")

    override fun help(context: Context): String = "Mutate config, labels, env, layers, or attach an OCI artifact."

    override suspend fun run() {
        val src = parseRef(imageRaw.removePrefix("docker://"))
        val dest = tag?.let { parseRef(it.removePrefix("docker://")) } ?: src
        val selected = platform.selectedPlatform()

        createClient(auth, tls.verifyTls).use { client ->
            val resolved = if (selected != null) client.images().resolve(src, selected) else client.images().resolve(src)
            if (src.repositoryRef != dest.repositoryRef && attachFile == null) {
                client.images().copy(src.withDigest(resolved.digest), dest.repositoryRef.withDigest(resolved.digest))
            }

            attachFile?.let { file ->
                val blob = client.pushBlob(dest.repositoryRef, BlobSource.of(file))
                val emptyConfig = "{}".encodeToByteArray()
                val cfgBlob = client.pushBlob(dest.repositoryRef, BlobSource.of(emptyConfig))
                val subject = Descriptor(resolved.manifest.mediaType, resolved.digest, resolved.manifest.size.toLong())
                val artifactManifest = ImageManifest(
                    schemaVersion = 2,
                    mediaType = MediaTypes.OCI_MANIFEST,
                    artifactType = artifactType,
                    config = Descriptor(MediaTypes.OCI_EMPTY, cfgBlob.digest, cfgBlob.size),
                    layers = listOf(Descriptor("application/octet-stream", blob.digest, blob.size)),
                    subject = subject,
                    annotations = parseKeyValues(annotations),
                )
                val manifestBytes = artifactManifest.encode()
                val manifestDigest = Digest.of(manifestBytes)
                val pushed =
                    client.putManifest(
                        dest.repositoryRef.withDigest(manifestDigest),
                        manifestBytes,
                        MediaTypes.OCI_MANIFEST,
                    )
                if (pushed.subject == null) {
                    val existing = client.referrers(dest.repositoryRef, resolved.digest)
                    val entry = Descriptor(
                        mediaType = MediaTypes.OCI_MANIFEST,
                        digest = pushed.digest,
                        size = pushed.size,
                        artifactType = artifactType,
                        annotations = parseKeyValues(annotations),
                    )
                    val updated = existing.filterNot { it.digest == pushed.digest } + entry
                    val fallbackIndex = ImageIndex(MediaTypes.OCI_INDEX, updated).encode()
                    client.putManifest(
                        dest.repositoryRef.withTag(Tag("sha256-${resolved.digest.hex}")),
                        fallbackIndex,
                        MediaTypes.OCI_INDEX,
                    )
                }
                println("attached ${pushed.digest} -> $subject")
                return
            }

            val oldConfig = resolved.config.parsed
            val oldContainer = oldConfig.config ?: ContainerConfig()
            val newLabels = oldContainer.labels + parseKeyValues(labels)
            val newEnv = mergeEnv(oldContainer.env, envs)
            val newContainer = oldContainer.copy(
                labels = newLabels,
                env = newEnv,
                entrypoint = entrypoint?.split(',') ?: oldContainer.entrypoint,
                cmd = cmd?.split(',') ?: oldContainer.cmd,
            )

            var manifest = resolved.manifest.parsed as ImageManifest
            val diffIds = oldConfig.rootfs.diffIds.toMutableList()
            val layers = manifest.layers.toMutableList()

            for (layerPath in appendLayers) {
                val rawBytes = Files.readAllBytes(layerPath)
                val (tarBytes, gzBytes) = if (isGzip(rawBytes)) {
                    GZIPInputStream(ByteArrayInputStream(rawBytes)).readAllBytes() to rawBytes
                } else {
                    val out = ByteArrayOutputStream()
                    GZIPOutputStream(out).use { it.write(rawBytes) }
                    rawBytes to out.toByteArray()
                }
                diffIds += Digest.of(tarBytes)
                val pushedBlob = client.pushBlob(dest.repositoryRef, BlobSource.of(gzBytes))
                layers += Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, pushedBlob.digest, pushedBlob.size)
            }

            val newConfig = oldConfig.copy(config = newContainer, rootfs = RootFs(oldConfig.rootfs.type, diffIds))
            val configBytes = newConfig.encode()
            val pushedConfig = client.pushBlob(dest.repositoryRef, BlobSource.of(configBytes))
            val newAnnotations = manifest.annotations + parseKeyValues(annotations)
            val newManifest = manifest.copy(
                config = manifest.config.copy(digest = pushedConfig.digest, size = pushedConfig.size),
                layers = layers,
                annotations = newAnnotations,
            )
            val mediaType = newManifest.mediaType ?: MediaTypes.OCI_MANIFEST
            val pushed = client.putManifest(dest, newManifest.encode(), mediaType)
            println("$dest@${pushed.digest}")
        }
    }

    private fun parseKeyValues(items: List<String>): Map<String, String> = items.associate { item ->
        val eq = item.indexOf('=')
        if (eq <= 0) throw UsageError("expected KEY=VALUE, got: $item")
        item.substring(0, eq) to item.substring(eq + 1)
    }

    private fun mergeEnv(existing: List<String>, updates: List<String>): List<String> {
        val map = LinkedHashMap<String, String>()
        for (entry in existing + updates) {
            val eq = entry.indexOf('=')
            if (eq <= 0) throw UsageError("expected VAR=VALUE, got: $entry")
            map[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
        return map.entries.map { (k, v) -> "$k=$v" }
    }

    private fun isGzip(bytes: ByteArray): Boolean = bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()
}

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
            for (srcRaw in sourcesRaw) {
                val src = parseRef(srcRaw.removePrefix("docker://"))
                val resolved = client.images().resolve(src)
                if (src.repositoryRef != dest.repositoryRef) {
                    client.images().copy(src.withDigest(resolved.digest), dest.repositoryRef.withDigest(resolved.digest))
                }
                descriptors += Descriptor(
                    mediaType = resolved.manifest.mediaType,
                    digest = resolved.digest,
                    size = resolved.manifest.size.toLong(),
                    platform = resolved.platform,
                )
            }
            val index = ImageIndex(MediaTypes.OCI_INDEX, descriptors)
            val pushed = client.putManifest(dest, index.encode(), MediaTypes.OCI_INDEX)
            println("$dest@${pushed.digest}")
        }
    }
}
