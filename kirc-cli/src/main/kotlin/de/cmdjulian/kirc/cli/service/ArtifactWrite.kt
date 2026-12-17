package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.parseRef
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import kotlinx.serialization.Serializable
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.DigestOutputStream
import java.util.UUID

/** The artifact type of a pushed artifact with an empty config and no `--artifact-type`. */
internal const val DEFAULT_ARTIFACT_TYPE = "application/vnd.oci.artifact.v1"

/** The media type of a pushed file without `:TYPE`. */
internal const val DEFAULT_FILE_MEDIA_TYPE = "application/octet-stream"

/**
 * Pushes [files] (`PATH[:MEDIA_TYPE]` each) as one OCI artifact to [reference] (`repository[:tag]`; without a tag by
 * digest only), of [artifactType] (default [DEFAULT_ARTIFACT_TYPE] with an empty config), with the JSON [config]
 * (`PATH[:MEDIA_TYPE]`), manifest [annotations] (`KEY=VALUE`) and, with [subject], referring to that image (a tag or
 * digest in the same repository; [platform] picks one platform manifest of an index).
 */
internal data class ArtifactPushRequest(
    val reference: String,
    val files: List<String>,
    val artifactType: String? = null,
    val config: String? = null,
    val subject: String? = null,
    val platform: String? = null,
    val annotations: List<String> = emptyList(),
    val access: RegistryAccess = RegistryAccess(),
    val dryRun: Boolean = false,
)

/** The receipt of `artifact push`: where the artifact went, its digest, files and subject. */
@Serializable
internal data class ArtifactPushOutput(
    val reference: String,
    val digest: String? = null,
    val artifactType: String? = null,
    val files: List<ArtifactFile>,
    val subject: String? = null,
    /** The `sha256-<digest>` tag updated for a registry without the referrers API. */
    val referrersTag: String? = null,
    val dryRun: Boolean = false,
)

/** Pulls the files of artifact [reference] into the directory [destination] (default `.`), or a tar to stdout for `-`. */
internal data class ArtifactPullRequest(
    val reference: String,
    val destination: String? = null,
    val overwrite: Boolean = false,
    val access: RegistryAccess = RegistryAccess(),
)

/** A pulled file: its name in the directory or tar, the file it came from and its digest and size. */
@Serializable
internal data class PulledFile(val name: String, val path: String? = null, val mediaType: String, val digest: String, val size: Long)

/** The receipt of `artifact pull`. */
@Serializable
internal data class ArtifactPullOutput(val reference: String, val digest: String, val destination: String, val files: List<PulledFile>)

/** Deletes the artifact [reference] (a tag or `repo@digest`) from its registry. */
internal data class ArtifactRmRequest(val reference: String, val access: RegistryAccess = RegistryAccess(), val dryRun: Boolean = false)

/** The receipt of `artifact rm`. */
@Serializable
internal data class ArtifactRmOutput(
    val reference: String,
    val digest: String,
    val kind: String,
    val subject: String? = null,
    /** The `sha256-<digest>` tag the entry was removed from (a registry without the referrers API). */
    val referrersTag: String? = null,
    val deleted: Boolean,
    val dryRun: Boolean = false,
)

private class FileSpec(val path: Path, val mediaType: String) {
    val title: String = path.fileName.toString()
}

/** `PATH[:MEDIA_TYPE]`: a media type has a `/`, so `a:b.txt` stays a path. */
private fun parseFileSpec(spec: String, defaultType: String): FileSpec {
    val colon = spec.lastIndexOf(':')
    val (path, type) = if (colon > 0 && '/' in spec.substring(colon + 1)) {
        spec.substring(0, colon) to spec.substring(colon + 1)
    } else {
        spec to defaultType
    }
    val file = Path.of(path)
    StdioPolicy.checkReadable(file)
    if (!Files.isRegularFile(file)) throw InvalidRequestException("file not found or not a regular file: $path")
    return FileSpec(file, type)
}

private fun registryReference(value: String, command: String): ImageReference = when (val location = parseImageLocation(value)) {
    is ImageLocation.RegistryRefLoc -> location.reference
    else -> throw InvalidRequestException("$command works on registries only, got $value")
}

/** Whether [value] names a repository without a tag or digest (`ghcr.io/org/app`, not `…/app:1`). */
private fun hasNoVersion(value: String): Boolean = '@' !in value && ':' !in value.substringAfterLast('/')

/** Pushes the artifact of [request]; see [ArtifactPushRequest]. */
internal suspend fun pushArtifact(request: ArtifactPushRequest, progress: OperationProgress = OperationProgress.None): ArtifactPushOutput {
    val target = registryReference(request.reference, "artifact push")
    if (target.digest !=
        null
    ) {
        throw InvalidRequestException("artifact push takes a repository or a tag, not a digest: ${request.reference}")
    }
    val byDigest = hasNoVersion(request.reference.removePrefix("docker://"))
    if (byDigest && request.subject == null) {
        throw InvalidRequestException(
            "${request.reference} has no tag: name one (repo:tag), or attach the artifact to an image with --subject",
        )
    }
    if (request.files.isEmpty()) throw InvalidRequestException("artifact push needs at least one FILE")
    val files = request.files.map { parseFileSpec(it, DEFAULT_FILE_MEDIA_TYPE) }
    files.groupBy { it.title }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
        throw InvalidRequestException("two files are named $it; an artifact names each file once")
    }
    val config = request.config?.let { parseFileSpec(it, MediaTypes.OCI_CONFIG) }
    val artifactType = request.artifactType ?: DEFAULT_ARTIFACT_TYPE.takeIf { config == null }
    val annotations = parseAnnotations(request.annotations)
    val subjectRef = request.subject?.let { subject ->
        parseRef(subject.removePrefix("docker://")).also {
            if (it.repositoryRef != target.repositoryRef) {
                throw InvalidRequestException(
                    "--subject must be in the repository of the artifact (${target.repositoryRef}), got ${it.repositoryRef}",
                )
            }
        }
    }
    val platform = request.platform?.let(::parsePlatform)
    if (platform != null &&
        subjectRef == null
    ) {
        throw InvalidRequestException("--platform selects the manifest of --subject; give --subject")
    }
    val shownTarget = if (byDigest) target.repositoryRef.toString() else target.toString()
    val plannedFiles = files.map { ArtifactFile(it.title, it.mediaType, "", Files.size(it.path)) }
    if (request.dryRun) {
        return ArtifactPushOutput(shownTarget, artifactType = artifactType, files = plannedFiles, subject = request.subject, dryRun = true)
    }

    return createClient(request.access, listOf(target.registry)).use { client ->
        val repository = target.repositoryRef
        val subject = subjectRef?.let {
            progress.step("Resolving $it")
            if (platform != null) {
                client.images().resolve(it, platform).descriptor.copy(platform = null, annotations = emptyMap())
            } else {
                client.manifest(it).let { manifest -> Descriptor(manifest.mediaType, manifest.digest, manifest.size.toLong()) }
            }
        }
        progress.transfer("Pushing")
        val keys = files.map { it.title }
        files.forEachIndexed { i, file ->
            progress.layer(LayerProgress(ProgressEvent.Kind.QUEUED, keys[i], 0, plannedFiles[i].size, files.size))
        }
        val layers = files.mapIndexed { i, file ->
            val size = plannedFiles[i].size
            progress.layer(LayerProgress(ProgressEvent.Kind.STARTED, keys[i], 0, size, files.size))
            val pushed = client.pushBlob(repository, BlobSource.of(file.path))
            progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, keys[i], size, size, files.size))
            Descriptor(file.mediaType, pushed.digest, pushed.size, annotations = mapOf(TITLE_ANNOTATION to file.title))
        }
        progress.step("Pushing the manifest")
        val configDescriptor = if (config != null) {
            val pushed = client.pushBlob(repository, BlobSource.of(config.path))
            Descriptor(config.mediaType, pushed.digest, pushed.size)
        } else {
            val pushed = client.pushBlob(repository, BlobSource.of(EMPTY_JSON))
            Descriptor(MediaTypes.OCI_EMPTY, pushed.digest, pushed.size)
        }
        val manifest = ImageManifest(
            schemaVersion = 2,
            mediaType = MediaTypes.OCI_MANIFEST,
            artifactType = artifactType,
            config = configDescriptor,
            layers = layers,
            subject = subject,
            annotations = annotations,
        )
        val bytes = manifest.encode()
        val digest = Digest.of(bytes)
        val pushed = client.putManifest(if (byDigest) repository.withDigest(digest) else target, bytes, MediaTypes.OCI_MANIFEST)
        val referrersTag = if (subject != null && pushed.subject == null) {
            // like the referrers API: without an artifact type the config media type stands in
            val type = artifactType ?: configDescriptor.mediaType
            val entry = Descriptor(MediaTypes.OCI_MANIFEST, pushed.digest, pushed.size, artifactType = type, annotations = annotations)
            addToReferrersTag(client, repository, subject.digest, entry)
        } else {
            null
        }
        ArtifactPushOutput(
            reference = shownTarget,
            digest = pushed.digest.toString(),
            artifactType = artifactType,
            files = layers.map { ArtifactFile(it.annotations[TITLE_ANNOTATION], it.mediaType, it.digest.toString(), it.size) },
            subject = subject?.digest?.toString(),
            referrersTag = referrersTag,
        )
    }
}

private val EMPTY_JSON = "{}".encodeToByteArray()

private fun parseAnnotations(items: List<String>): Map<String, String> = items.associate { item ->
    val eq = item.indexOf('=')
    if (eq <= 0) throw InvalidRequestException("expected KEY=VALUE, got: $item")
    item.substring(0, eq) to item.substring(eq + 1)
}

/** The referrers tag scheme's tag for [subject]: `sha256-<hex>`. */
private fun referrersTag(subject: Digest): Tag = Tag("${subject.algorithm.value}-${subject.hex}")

/**
 * Adds [entry] to the referrers tag of [subject] (the OCI fallback for registries without the referrers API) and
 * returns the tag.
 */
internal suspend fun addToReferrersTag(
    client: SuspendingRegistryClient,
    repository: RepositoryRef,
    subject: Digest,
    entry: Descriptor,
): String {
    val existing = client.referrers(repository, subject)
    val updated = existing.filterNot { it.digest == entry.digest } + entry
    val tag = repository.withTag(referrersTag(subject))
    client.putManifest(tag, ImageIndex(MediaTypes.OCI_INDEX, updated).encode(), MediaTypes.OCI_INDEX)
    return tag.toString()
}

/**
 * Removes [digest] from the referrers tag of [subject] if that tag lists it: the index is rewritten without it, or
 * deleted when it was the last entry. Returns the tag, or null when there was nothing to change.
 */
private suspend fun removeFromReferrersTag(
    client: SuspendingRegistryClient,
    repository: RepositoryRef,
    subject: Digest,
    digest: Digest,
): String? {
    val tag = repository.withTag(referrersTag(subject))
    client.headManifest(tag) ?: return null
    val index = client.manifest(tag).parsed as? ImageIndex ?: return null
    if (index.manifests.none { it.digest == digest }) return null
    val remaining = index.manifests.filterNot { it.digest == digest }
    if (remaining.isEmpty()) {
        client.deleteManifest(repository.withDigest(client.manifest(tag).digest))
    } else {
        client.putManifest(tag, index.copy(manifests = remaining).encode(), index.mediaType ?: MediaTypes.OCI_INDEX)
    }
    return tag.toString()
}

/** Pulls the artifact of [request]: each file into the destination directory, or one tar to [stdout] for `-`. */
internal suspend fun pullArtifact(
    request: ArtifactPullRequest,
    stdout: OutputStream,
    progress: OperationProgress = OperationProgress.None,
): ArtifactPullOutput {
    progress.step("Resolving ${request.reference}")
    return openArtifact(request.reference, request.access).use { artifact ->
        val names = fileNames(artifact)
        val destination = request.destination ?: "."
        val reading = ArtifactReads(artifact, progress)
        progress.transfer("Pulling")
        val pulled = runInterruptibly {
            if (destination == "-") {
                pullToTar(reading, names, stdout)
            } else {
                pullToDirectory(reading, names, Path.of(destination), request.overwrite)
            }
        }
        ArtifactPullOutput(artifact.name, artifact.descriptor.digest.toString(), destination, pulled)
    }
}

/** The files of [artifact], each read reported to [progress]. */
private class ArtifactReads(val artifact: OpenedArtifact, private val progress: OperationProgress) {
    fun open(layer: Descriptor): InputStream = reportingRead(artifact.openBlob(layer), layer, progress, artifact.manifest.layers.size)
}

/**
 * The name of each file of [artifact] when pulled: its title (a relative path without `..`), else, for the chart and
 * provenance layers of a Helm chart, `<name>-<version>.tgz` and `.tgz.prov` from its config as `helm package` names them,
 * else its kind or short digest; names that would repeat get the short digest appended.
 */
private fun fileNames(artifact: OpenedArtifact): List<String> {
    val helm by lazy { helmChartBaseName(artifact) }
    val names = artifact.files.map { file ->
        val title = file.title
        if (title != null) {
            val path = Path.of(title).normalize()
            if (leavesDirectory(title, path)) {
                throw OperationFailedException("${artifact.name} names a file '$title' outside the destination; refusing to pull it")
            }
            path.toString()
        } else {
            helmFileName(file.mediaType) { helm } ?: file.name
        }
    }
    val counts = names.groupingBy { it }.eachCount()
    return names.mapIndexed { i, name ->
        if (counts.getValue(name) > 1) "$name-${artifact.files[i].digest.substringAfter(':').take(SHORT_NAME_DIGEST)}" else name
    }
}

private const val SHORT_NAME_DIGEST = 12

/** The file name of a Helm chart layer of [mediaType], for the chart named [baseName] (`<name>-<version>`, if known). */
private fun helmFileName(mediaType: String, baseName: () -> String?): String? = when (mediaType) {
    HELM_CHART_MEDIA_TYPE -> baseName()?.let { "$it.tgz" }
    HELM_PROVENANCE_MEDIA_TYPE -> baseName()?.let { "$it.tgz.prov" }
    else -> null
}

/**
 * Whether the file [title] (as [path], normalized) is no file inside the destination directory: outside it, the
 * directory itself, or a name with control characters.
 */
private fun leavesDirectory(title: String, path: Path): Boolean =
    title.isBlank() || title.contains('\\') || title.any { it.isISOControl() } || path.isAbsolute ||
        path.startsWith("..") || path.toString().isEmpty() || path.toString() == "."

private fun pullToDirectory(reading: ArtifactReads, names: List<String>, directory: Path, overwrite: Boolean): List<PulledFile> {
    val artifact = reading.artifact
    val targets = names.map { directory.resolve(it) }
    if (!overwrite) {
        targets.firstOrNull { Files.exists(it) }?.let { throw InvalidRequestException("$it exists; pass --overwrite to replace it") }
    }
    return artifact.manifest.layers.mapIndexed { i, layer ->
        val target = targets[i]
        Files.createDirectories(target.toAbsolutePath().parent)
        // created like any file the user writes (0666 less the umask), not 0600 as createTempFile would
        val temporary = target.toAbsolutePath().parent.resolve(".kirc-pull-${UUID.randomUUID()}.part")
        try {
            Files.newOutputStream(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                copyVerified(reading, layer, out)
            }
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        PulledFile(names[i], target.toString(), layer.mediaType, layer.digest.toString(), layer.size)
    }
}

private fun pullToTar(reading: ArtifactReads, names: List<String>, stdout: OutputStream): List<PulledFile> {
    val artifact = reading.artifact
    val tar = TarArchiveOutputStream(NonClosing(stdout))
    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
    tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
    val files = artifact.manifest.layers.mapIndexed { i, layer ->
        tar.putArchiveEntry(TarArchiveEntry(names[i]).apply { size = layer.size })
        copyVerified(reading, layer, NonClosing(tar))
        tar.closeArchiveEntry()
        PulledFile(names[i], null, layer.mediaType, layer.digest.toString(), layer.size)
    }
    tar.finish()
    tar.close()
    stdout.flush()
    return files
}

/** Copies blob [layer] to [out] and fails when its bytes do not match the layer's digest or size. */
private fun copyVerified(reading: ArtifactReads, layer: Descriptor, out: OutputStream) {
    val digest = layer.digest.algorithm.newMessageDigest()
    val written = reading.open(layer).use { input -> input.transferTo(DigestOutputStream(out, digest)) }
    out.flush()
    val actual = Digest.parse("${layer.digest.algorithm.value}:${digest.digest().toHexString()}")
    if (actual != layer.digest || written != layer.size) {
        throw OperationFailedException("${layer.digest} does not match its content (got $actual, $written bytes)")
    }
}

/** [out] whose close only flushes, so a tar entry or the tar itself does not close stdout. */
private class NonClosing(private val out: OutputStream) : OutputStream() {
    override fun write(b: Int) = out.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)

    override fun flush() = out.flush()

    override fun close() = out.flush()
}

/**
 * Deletes the artifact of [request] and removes it from the referrers tag of its subject. Images are refused, and so
 * is a BuildKit attestation: it is an entry of the image index, so removing it changes the image digest.
 */
@Suppress("SwallowedException") // the message carries the cause
internal suspend fun removeArtifact(request: ArtifactRmRequest, progress: OperationProgress = OperationProgress.None): ArtifactRmOutput {
    val reference = registryReference(request.reference, "artifact rm")
    progress.step("Resolving ${request.reference}")
    val (descriptor, manifest) = try {
        openArtifact(request.reference, request.access).use { it.descriptor to it.manifest }
    } catch (e: OperationFailedException) {
        // an image is deleted with delete, not inspected: the hint of the read commands does not fit here
        if (e.message?.contains(" is an image, not an artifact") != true) throw e
        throw OperationFailedException("${request.reference} is an image, not an artifact\nhint: kirc delete ${request.reference}")
    }
    val kind = artifactKind(manifest)
    if (manifest.subject == null && manifest.layers.any { it.annotations[PREDICATE_TYPE_ANNOTATION] != null }) {
        throw OperationFailedException(
            "${request.reference} is a BuildKit attestation inside the image index; removing it changes the image digest" +
                "\nhint: kirc mutate --strip-attestations IMAGE",
        )
    }
    val output = ArtifactRmOutput(
        reference = displayLocation(request.reference),
        digest = descriptor.digest.toString(),
        kind = kind.id,
        subject = manifest.subject?.digest?.toString(),
        deleted = false,
        dryRun = request.dryRun,
    )
    if (request.dryRun) return output
    progress.step("Deleting ${descriptor.digest}")
    return createClient(request.access, listOf(reference.registry)).use { client ->
        val repository = reference.repositoryRef
        client.deleteManifest(repository.withDigest(descriptor.digest))
        val tag = manifest.subject?.let { subject ->
            try {
                removeFromReferrersTag(client, repository, subject.digest, descriptor.digest)
            } catch (e: KircException) {
                throw OperationFailedException("deleted ${descriptor.digest}, but could not update the referrers tag: ${e.message}")
            }
        }
        output.copy(deleted = true, referrersTag = tag)
    }
}
