package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.MutateOutput
import de.cmdjulian.kirc.cli.checkingInterrupts
import de.cmdjulian.kirc.cli.parseRef
import de.cmdjulian.kirc.cli.runInterruptibly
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

/** The default artifact type of an attached file. */
internal const val DEFAULT_ARTIFACT_TYPE = "application/vnd.oci.artifact.v1"

/**
 * Mutates [image] and pushes the result to [tag] (default: [image] itself): sets [labels], [env] (`KEY=VALUE` each),
 * manifest [annotations], [entrypoint] and [cmd], and appends the tar or tar.gz [appendLayers]. Or, with [attachFile],
 * pushes that file as an OCI 1.1 artifact of [artifactType] referring to the image, leaving the image alone.
 * [platform] selects the platform image of a multi-platform tag. Credentials as for [IndexCreateRequest].
 */
internal data class MutateRequest(
    val image: String,
    val tag: String? = null,
    val platform: String? = null,
    val labels: List<String> = emptyList(),
    val env: List<String> = emptyList(),
    val annotations: List<String> = emptyList(),
    val entrypoint: List<String>? = null,
    val cmd: List<String>? = null,
    val appendLayers: List<Path> = emptyList(),
    val attachFile: Path? = null,
    val artifactType: String = DEFAULT_ARTIFACT_TYPE,
    val auth: AuthSettings = AuthSettings(),
    val srcAuth: AuthSettings = AuthSettings(),
    val destAuth: AuthSettings = AuthSettings(),
    val insecure: Boolean = false,
    val dryRun: Boolean = false,
)

/** The receipt of a mutation and the one-line summary the CLI prints without `--json`. */
internal data class MutateResult(val output: MutateOutput, val summary: String)

/** Mutates images; [layerPreparer] prepares an appended layer file, see [prepareAppendedLayer]; tests replace it. */
internal class MutateOperation(private val layerPreparer: (Path) -> AppendedLayer = ::prepareAppendedLayer) {
    /** Mutates the image of [request] or attaches its file. */
    suspend fun mutate(request: MutateRequest): MutateResult {
        val src = parseRef(request.image.removePrefix("docker://"))
        val dest = request.tag?.let { parseRef(it.removePrefix("docker://")) } ?: src
        val selected = request.platform?.let(::parsePlatform)
        val parsedLabels = parseKeyValues(request.labels)
        val parsedAnnotations = parseKeyValues(request.annotations)
        mergeEnv(emptyList(), request.env)
        rejectAttachWithMutations(request)
        (request.appendLayers + listOfNotNull(request.attachFile)).forEach { file ->
            // like the CLI's path checks: a pipe (`<(...)`) is fine, a directory is not
            StdioPolicy.checkReadable(file)
            if (!Files.exists(file) || Files.isDirectory(file)) throw InvalidRequestException("file not found or a directory: $file")
        }

        if (request.dryRun) return dryRun(request, src, dest, selected)

        val registries = setOf(src.registry, dest.registry)
        val credentials = SourceDestinationAuth(request.auth, request.srcAuth, request.destAuth)
        return registryClient(credentials.source(listOf(src.registry), dest.registry), request.insecure, registries).use { srcClient ->
            registryClient(credentials.destination(dest.registry), request.insecure, registries).use { client ->
                Mutation(request, srcClient, client, src, dest).run(selected, parsedLabels, parsedAnnotations)
            }
        }
    }

    private fun dryRun(request: MutateRequest, src: ImageReference, dest: ImageReference, selected: Platform?): MutateResult {
        val output = MutateOutput(source = src.toString(), destination = dest.toString(), platform = selected?.toString(), dryRun = true)
        val summary = if (request.attachFile != null) {
            "DRY-RUN: would attach ${request.attachFile} to $src"
        } else {
            "DRY-RUN: would mutate $src -> $dest"
        }
        return MutateResult(output, summary)
    }

    /**
     * An attach pushes an artifact that refers to the image and leaves the image itself alone, so a config or layer
     * mutation given with it would be dropped silently. Annotations stay allowed: they annotate the artifact. The
     * artifact goes next to the image by digest, so a tag would neither be created nor hold the image.
     */
    private fun rejectAttachWithMutations(request: MutateRequest) {
        if (request.attachFile == null) return
        val mutations = buildList {
            if (request.labels.isNotEmpty()) add("--label")
            if (request.env.isNotEmpty()) add("--env")
            if (request.entrypoint != null) add("--entrypoint")
            if (request.cmd != null) add("--cmd")
            if (request.appendLayers.isNotEmpty()) add("--append")
        }
        if (mutations.isNotEmpty()) {
            throw InvalidRequestException(
                "--attach cannot be combined with ${mutations.joinToString()}; run them as separate mutate commands",
            )
        }
        if (request.tag != null) {
            throw InvalidRequestException(
                "--attach pushes the artifact into the repository of IMAGE and creates no tag, so it takes no --tag",
            )
        }
    }

    private inner class Mutation(
        private val request: MutateRequest,
        private val srcClient: SuspendingRegistryClient,
        private val client: SuspendingRegistryClient,
        private val src: ImageReference,
        private val dest: ImageReference,
    ) {
        suspend fun run(selected: Platform?, parsedLabels: Map<String, String>, parsedAnnotations: Map<String, String>): MutateResult {
            request.attachFile?.let { file ->
                // without a platform the artifact refers to what the tag points to (an index as a whole), with a
                // platform to that platform's image manifest
                val subject = if (selected != null) {
                    srcClient.images().resolve(src, selected).descriptor.copy(platform = null)
                } else {
                    srcClient.manifest(src).let { Descriptor(it.mediaType, it.digest, it.size.toLong()) }
                }
                return attachArtifact(subject, file, parsedAnnotations)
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
            val newContainer = oldContainer.copy(
                labels = oldContainer.labels + parsedLabels,
                env = mergeEnv(oldContainer.env, request.env),
                entrypoint = request.entrypoint ?: oldContainer.entrypoint,
                cmd = request.cmd ?: oldContainer.cmd,
            )

            val manifest = resolved.manifest.parsed as ImageManifest
            val diffIds = oldConfig.rootfs.diffIds.toMutableList()
            val layers = manifest.layers.toMutableList()

            for (layerPath in request.appendLayers) {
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
            return pushMutatedManifest(resolved, newManifest)
        }

        private suspend fun attachArtifact(subject: Descriptor, file: Path, parsedAnnotations: Map<String, String>): MutateResult {
            val blob = client.pushBlob(dest.repositoryRef, BlobSource.of(file))
            val cfgBlob = client.pushBlob(dest.repositoryRef, BlobSource.of("{}".encodeToByteArray()))
            val artifactManifest = ImageManifest(
                schemaVersion = 2,
                mediaType = MediaTypes.OCI_MANIFEST,
                artifactType = request.artifactType,
                config = Descriptor(MediaTypes.OCI_EMPTY, cfgBlob.digest, cfgBlob.size),
                layers = listOf(Descriptor("application/octet-stream", blob.digest, blob.size)),
                subject = subject,
                annotations = parsedAnnotations,
            )
            val manifestBytes = artifactManifest.encode()
            val pushed = client.putManifest(dest.repositoryRef.withDigest(Digest.of(manifestBytes)), manifestBytes, MediaTypes.OCI_MANIFEST)
            if (pushed.subject == null) {
                val existing = client.referrers(dest.repositoryRef, subject.digest)
                val entry = Descriptor(
                    mediaType = MediaTypes.OCI_MANIFEST,
                    digest = pushed.digest,
                    size = pushed.size,
                    artifactType = request.artifactType,
                    annotations = parsedAnnotations,
                )
                val updated = existing.filterNot { it.digest == pushed.digest } + entry
                val fallbackIndex = ImageIndex(MediaTypes.OCI_INDEX, updated).encode()
                client.putManifest(dest.repositoryRef.withTag(Tag("sha256-${subject.digest.hex}")), fallbackIndex, MediaTypes.OCI_INDEX)
            }
            val output = MutateOutput(
                source = src.toString(),
                destination = dest.toString(),
                attachedDigest = pushed.digest.toString(),
                subjectDigest = subject.digest.toString(),
            )
            return MutateResult(output, "attached ${pushed.digest} -> ${dest.repositoryRef.withDigest(subject.digest)}")
        }

        private suspend fun pushMutatedManifest(resolved: ResolvedImage, newManifest: ImageManifest): MutateResult {
            val mediaType = newManifest.mediaType ?: MediaTypes.OCI_MANIFEST
            val manifestBytes = newManifest.encode()
            val index = resolved.index
            if (index == null) {
                val target = pushTarget(dest, manifestBytes)
                val pushed = client.putManifest(target, manifestBytes, mediaType)
                val output = MutateOutput(source = src.toString(), destination = target.toString(), digest = pushed.digest.toString())
                return MutateResult(output, printable(target, pushed.digest))
            }
            // A multi-platform tag: push the mutated platform image by digest and point dest to a new index in which
            // only that platform's entry is replaced, so the other platforms stay reachable.
            val pushedManifest = client.putManifest(dest.repositoryRef.withDigest(Digest.of(manifestBytes)), manifestBytes, mediaType)
            val newIndex = replacePlatformEntry(
                index.parsed as ImageIndex,
                resolved.manifestDigest,
                Descriptor(mediaType, pushedManifest.digest, pushedManifest.size),
            )
            val indexMediaType = newIndex.mediaType ?: index.mediaType
            val indexBytes = newIndex.encode()
            val target = pushTarget(dest, indexBytes)
            val pushed = client.putManifest(target, indexBytes, indexMediaType)
            val output = MutateOutput(
                source = src.toString(),
                destination = target.toString(),
                digest = pushed.digest.toString(),
                platform = resolved.platform.toString(),
                platformDigest = pushedManifest.digest.toString(),
            )
            return MutateResult(output, "${printable(target, pushed.digest)} (${resolved.platform} -> ${pushedManifest.digest})")
        }
    }

    /**
     * Prepares [layerPath] off the operation's thread, so a cancel (Ctrl+C, SIGTERM, an MCP cancellation) interrupts the
     * gzip and deletes its temp file. A temp file that a cancel discards after the gzip finished (the result is dropped
     * when the operation is cancelled before it resumes) is deleted too.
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
private fun printable(target: ImageReference, digest: Digest): String = if (target.digest != null) target.toString() else "$target@$digest"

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
            if (it.digest == old) it.copy(mediaType = replacement.mediaType, digest = replacement.digest, size = replacement.size) else it
        }
    return index.copy(manifests = entries)
}

private fun checkDirectEntry(index: ImageIndex, manifest: Digest) {
    if (index.manifests.none { it.digest == manifest }) {
        throw OperationFailedException(
            "cannot mutate $manifest: it is not a direct entry of the image index (nested indexes are not supported)",
        )
    }
}

private fun parseKeyValues(items: List<String>): Map<String, String> = items.associate { item ->
    val eq = item.indexOf('=')
    if (eq <= 0) throw InvalidRequestException("expected KEY=VALUE, got: $item")
    item.substring(0, eq) to item.substring(eq + 1)
}

private fun mergeEnv(existing: List<String>, updates: List<String>): List<String> {
    val map = LinkedHashMap<String, String>()
    for (entry in existing + updates) {
        val eq = entry.indexOf('=')
        if (eq <= 0) throw InvalidRequestException("expected VAR=VALUE, got: $entry")
        map[entry.substring(0, eq)] = entry.substring(eq + 1)
    }
    return map.entries.map { (k, v) -> "$k=$v" }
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
