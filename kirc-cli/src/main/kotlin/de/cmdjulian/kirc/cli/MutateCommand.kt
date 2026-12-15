package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RootFs
import de.cmdjulian.kirc.model.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** [layerPreparer] prepares an `--append` layer file, see [prepareAppendedLayer]; tests replace it. */
internal class MutateCommand(private val layerPreparer: (Path) -> AppendedLayer = ::prepareAppendedLayer) :
    CoreSuspendingCliktCommand(name = "mutate") {
    private val auth by AuthOptions()
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val tls by TlsOptions()
    private val platform by PlatformOptions("mutate", default = "current platform; with --attach: the image or index IMAGE points to")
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
    private val tag: String? by option("-t", "--tag", help = "Destination reference (defaults to overwriting IMAGE; not with --attach)")
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be mutated without modifying the registry").flag()
    private val imageRaw: String by argument("IMAGE", help = "Source image reference")

    override fun help(context: Context): String = "Mutate config, labels, env, layers, or attach an OCI artifact."

    override suspend fun run() {
        val src = parseRef(imageRaw.removePrefix("docker://"))
        val dest = tag?.let { parseRef(it.removePrefix("docker://")) } ?: src
        val selected = platform.selectedPlatform()
        val parsedLabels = parseKeyValues(labels)
        val parsedAnnotations = parseKeyValues(annotations)
        mergeEnv(emptyList(), envs)
        rejectAttachWithMutations()
        val isJson = json || globalConfig().json

        if (dryRun) {
            printDryRun(src, dest, selected, isJson)
            return
        }

        val registries = setOf(src.registry, dest.registry)
        val credentials = SourceDestinationAuth(auth, srcAuth, destAuth)
        registryClient(credentials.source(listOf(src.registry), dest.registry), tls.insecure, registries).use { srcClient ->
            registryClient(credentials.destination(dest.registry), tls.insecure, registries).use { client ->
                mutate(srcClient, client, src, dest, selected, parsedLabels, parsedAnnotations, isJson)
            }
        }
    }

    @Suppress("LongParameterList") // the clients, references and parsed options of the command
    private suspend fun mutate(
        srcClient: SuspendingRegistryClient,
        client: SuspendingRegistryClient,
        src: ImageReference,
        dest: ImageReference,
        selected: Platform?,
        parsedLabels: Map<String, String>,
        parsedAnnotations: Map<String, String>,
        isJson: Boolean,
    ) {
        attachFile?.let { file ->
            // without --platform the artifact refers to what the tag points to (an index as a whole), with
            // --platform to that platform's image manifest
            val subject = if (selected != null) {
                srcClient.images().resolve(src, selected).descriptor.copy(platform = null)
            } else {
                srcClient.manifest(src).let { Descriptor(it.mediaType, it.digest, it.size.toLong()) }
            }
            attachArtifact(client, src, dest, subject, file, isJson)
            return
        }

        val resolved = if (selected != null) srcClient.images().resolve(src, selected) else srcClient.images().resolve(src)
        if (src.repositoryRef != dest.repositoryRef) {
            srcClient.images().copy(
                src.withDigest(resolved.digest),
                dest.repositoryRef.withDigest(resolved.digest),
                destinationClient = client,
            )
        }

        resolved.index?.let { checkDirectEntry(it.parsed as ImageIndex, resolved.manifestDigest) }
        val oldConfig = resolved.config.parsed
        val oldContainer = oldConfig.config ?: ContainerConfig()
        val newLabels = oldContainer.labels + parsedLabels
        val newEnv = mergeEnv(oldContainer.env, envs)
        val newContainer = oldContainer.copy(
            labels = newLabels,
            env = newEnv,
            entrypoint = entrypoint?.split(',') ?: oldContainer.entrypoint,
            cmd = cmd?.split(',') ?: oldContainer.cmd,
        )

        val manifest = resolved.manifest.parsed as ImageManifest
        val diffIds = oldConfig.rootfs.diffIds.toMutableList()
        val layers = manifest.layers.toMutableList()

        for (layerPath in appendLayers) {
            val prepared = prepareInterruptibly(layerPath)
            try {
                diffIds += prepared.diffId
                val pushedBlob = client.pushBlob(dest.repositoryRef, BlobSource.of(prepared.blob))
                layers += Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, pushedBlob.digest, pushedBlob.size)
            } finally {
                if (prepared.temporary) Files.deleteIfExists(prepared.blob)
            }
        }

        val newConfig = oldConfig.copy(config = newContainer, rootfs = RootFs(oldConfig.rootfs.type, diffIds))
        val pushedConfig = client.pushBlob(dest.repositoryRef, BlobSource.of(newConfig.encode()))
        val newManifest = manifest.copy(
            config = manifest.config.copy(digest = pushedConfig.digest, size = pushedConfig.size),
            layers = layers,
            annotations = manifest.annotations + parsedAnnotations,
        )
        pushMutatedManifest(client, src, dest, resolved, newManifest, isJson)
    }

    /**
     * Prepares [layerPath] off the command's thread, so a cancel (Ctrl+C, SIGTERM) interrupts the gzip and deletes its
     * temp file. A temp file that a cancel discards after the gzip finished (the result is dropped when the command is
     * cancelled before it resumes) is deleted too.
     */
    private suspend fun prepareInterruptibly(layerPath: Path): AppendedLayer {
        val prepared = AtomicReference<AppendedLayer>()
        try {
            return runInterruptibly { layerPreparer(layerPath).also(prepared::set) }
        } catch (e: Throwable) {
            prepared.get()?.takeIf { it.temporary }?.let { Files.deleteIfExists(it.blob) }
            throw e
        }
    }

    /**
     * `--attach` pushes an artifact that refers to the image and leaves the image itself alone, so a config or layer
     * mutation given with it would be dropped silently. `--annotation` stays allowed: it annotates the artifact. The
     * artifact goes next to the image by digest, so a `--tag` would neither be created nor hold the image.
     */
    private fun rejectAttachWithMutations() {
        if (attachFile == null) return
        val mutations = buildList {
            if (labels.isNotEmpty()) add("--label")
            if (envs.isNotEmpty()) add("--env")
            if (entrypoint != null) add("--entrypoint")
            if (cmd != null) add("--cmd")
            if (appendLayers.isNotEmpty()) add("--append")
        }
        if (mutations.isNotEmpty()) {
            throw UsageError("--attach cannot be combined with ${mutations.joinToString()}; run them as separate mutate commands")
        }
        if (tag != null) {
            throw UsageError("--attach pushes the artifact into the repository of IMAGE and creates no tag, so it takes no --tag")
        }
    }

    private fun printDryRun(src: ImageReference, dest: ImageReference, selected: Platform?, isJson: Boolean) {
        if (isJson) {
            println(
                CliJson.encodeToString(
                    MutateOutput.serializer(),
                    MutateOutput(
                        source = src.toString(),
                        destination = dest.toString(),
                        platform = selected?.toString(),
                        dryRun = true,
                    ),
                ),
            )
        } else if (attachFile != null) {
            println("DRY-RUN: would attach $attachFile to $src")
        } else {
            println("DRY-RUN: would mutate $src -> $dest")
        }
    }

    @Suppress("LongParameterList") // source, destination and the subject of the command
    private suspend fun attachArtifact(
        client: SuspendingRegistryClient,
        src: ImageReference,
        dest: ImageReference,
        subject: Descriptor,
        file: Path,
        isJson: Boolean,
    ) {
        val blob = client.pushBlob(dest.repositoryRef, BlobSource.of(file))
        val cfgBlob = client.pushBlob(dest.repositoryRef, BlobSource.of("{}".encodeToByteArray()))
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
            val existing = client.referrers(dest.repositoryRef, subject.digest)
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
                dest.repositoryRef.withTag(Tag("sha256-${subject.digest.hex}")),
                fallbackIndex,
                MediaTypes.OCI_INDEX,
            )
        }
        if (isJson) {
            println(
                CliJson.encodeToString(
                    MutateOutput.serializer(),
                    MutateOutput(
                        source = src.toString(),
                        destination = dest.toString(),
                        attachedDigest = pushed.digest.toString(),
                        subjectDigest = subject.digest.toString(),
                    ),
                ),
            )
        } else {
            println("attached ${pushed.digest} -> ${dest.repositoryRef.withDigest(subject.digest)}")
        }
    }

    @Suppress("LongParameterList") // source, destination and the resolved image of the command
    private suspend fun pushMutatedManifest(
        client: SuspendingRegistryClient,
        src: ImageReference,
        dest: ImageReference,
        resolved: ResolvedImage,
        newManifest: ImageManifest,
        isJson: Boolean,
    ) {
        val mediaType = newManifest.mediaType ?: MediaTypes.OCI_MANIFEST
        val manifestBytes = newManifest.encode()
        val index = resolved.index
        if (index == null) {
            val target = pushTarget(dest, manifestBytes)
            val pushed = client.putManifest(target, manifestBytes, mediaType)
            if (isJson) {
                println(
                    CliJson.encodeToString(
                        MutateOutput.serializer(),
                        MutateOutput(
                            source = src.toString(),
                            destination = target.toString(),
                            digest = pushed.digest.toString(),
                        ),
                    ),
                )
            } else {
                println(printable(target, pushed.digest))
            }
            return
        }
        // A multi-platform tag: push the mutated platform image by digest and point dest to a new index in which
        // only that platform's entry is replaced, so the other platforms stay reachable.
        val pushedManifest =
            client.putManifest(dest.repositoryRef.withDigest(Digest.of(manifestBytes)), manifestBytes, mediaType)
        val newIndex = replacePlatformEntry(
            index.parsed as ImageIndex,
            resolved.manifestDigest,
            Descriptor(mediaType, pushedManifest.digest, pushedManifest.size),
        )
        val indexMediaType = newIndex.mediaType ?: index.mediaType
        val indexBytes = newIndex.encode()
        val target = pushTarget(dest, indexBytes)
        val pushed = client.putManifest(target, indexBytes, indexMediaType)
        if (isJson) {
            println(
                CliJson.encodeToString(
                    MutateOutput.serializer(),
                    MutateOutput(
                        source = src.toString(),
                        destination = target.toString(),
                        digest = pushed.digest.toString(),
                        platform = resolved.platform.toString(),
                        platformDigest = pushedManifest.digest.toString(),
                    ),
                ),
            )
        } else {
            println("${printable(target, pushed.digest)} (${resolved.platform} -> ${pushedManifest.digest})")
        }
    }

    /**
     * Where the mutated manifest [bytes] go for [dest]: a digest names the image before the mutation, so a digest
     * destination is pushed to its tag if it has one, otherwise by the digest of the new manifest.
     */
    private fun pushTarget(dest: ImageReference, bytes: ByteArray): ImageReference = when {
        dest.digest == null -> dest
        dest.tag != null -> ImageReference(dest.registry, dest.repository, dest.tag)
        else -> dest.repositoryRef.withDigest(Digest.of(bytes))
    }

    /** [target] with the pushed [digest] appended once. */
    private fun printable(target: ImageReference, digest: Digest): String =
        if (target.digest != null) target.toString() else "$target@$digest"

    /**
     * [index] with its entry for [old] pointing to [replacement] instead (platform and annotations kept). BuildKit
     * attestation manifests of [old] are dropped, they describe the image before the mutation. Fails if [old] is not a
     * direct entry of [index] (a nested index).
     */
    private fun replacePlatformEntry(index: ImageIndex, old: Digest, replacement: Descriptor): ImageIndex {
        checkDirectEntry(index, old)
        val entries = index.manifests
            .filterNot { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] == old.toString() }
            .map {
                if (it.digest ==
                    old
                ) {
                    it.copy(mediaType = replacement.mediaType, digest = replacement.digest, size = replacement.size)
                } else {
                    it
                }
            }
        return index.copy(manifests = entries)
    }

    private fun checkDirectEntry(index: ImageIndex, manifest: Digest) {
        if (index.manifests.none { it.digest == manifest }) {
            throw CliExecutionError(
                "cannot mutate $manifest: it is not a direct entry of the image index (nested indexes are not supported)",
            )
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
}

/**
 * A layer file ready to append: [diffId] is the digest of the uncompressed tar, [blob] the gzip file to push.
 * When [temporary] is true, [blob] is a temp file the caller deletes after the push.
 */
internal class AppendedLayer(val diffId: Digest, val blob: Path, val temporary: Boolean)

/**
 * Prepares [layerPath] (a tar or tar.gz) for appending, streaming it so memory use stays bounded whatever the layer
 * size: a gzip file is decompressed only to compute its diffID and is pushed as is; a plain tar is gzipped to a temp
 * file while its diffID is computed.
 *
 * It stops at the next read once the thread is interrupted (a cancelled command, see [runInterruptibly]) and deletes
 * the temp file: `Files.newInputStream` itself is uninterruptible.
 */
internal fun prepareAppendedLayer(layerPath: Path): AppendedLayer {
    val magic = Files.newInputStream(layerPath).use { it.readNBytes(2) }
    val isGzip = magic.size == 2 && magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()
    if (isGzip) {
        val diffId = GZIPInputStream(Files.newInputStream(layerPath).checkingInterrupts(), STREAM_BUFFER).use { Digest.compute(it) }
        return AppendedLayer(diffId, layerPath, temporary = false)
    }
    val tmp = Files.createTempFile("kirc-layer-", ".tar.gz")
    try {
        val sha = Digest.Algorithm.SHA256.newMessageDigest()
        DigestInputStream(Files.newInputStream(layerPath).checkingInterrupts(), sha).use { input ->
            GZIPOutputStream(Files.newOutputStream(tmp), STREAM_BUFFER).use { output -> input.transferTo(output) }
        }
        return AppendedLayer(Digest.parse("sha256:" + sha.digest().toHexString()), tmp, temporary = true)
    } catch (e: Throwable) {
        Files.deleteIfExists(tmp)
        throw e
    }
}

private const val STREAM_BUFFER = 64 * 1024
