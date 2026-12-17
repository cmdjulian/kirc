package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.AttestationBlob
import de.cmdjulian.kirc.cli.HistoryRow
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.InspectOutput
import de.cmdjulian.kirc.cli.InspectViewData
import de.cmdjulian.kirc.cli.LayerRow
import de.cmdjulian.kirc.cli.PlatformRow
import de.cmdjulian.kirc.cli.ReferrerEntry
import de.cmdjulian.kirc.cli.ReferrersOutput
import de.cmdjulian.kirc.cli.buildInspectOutput
import de.cmdjulian.kirc.cli.classifyAttestation
import de.cmdjulian.kirc.cli.openArchive
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.runCatchingUnlessCancelled
import de.cmdjulian.kirc.cli.sortTagsNewestFirst
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RepositoryRef

/** What `inspect` reports about an image. */
internal enum class InspectMode {
    /** Skopeo's `inspect` JSON ([InspectResult.Summary]). */
    SUMMARY,

    /** The digest of the manifest the image points to (the index of a multi-platform image). */
    DIGEST,

    /** The raw JSON of the manifest the image points to (with a platform: that platform's manifest). */
    RAW,

    /** The raw JSON of the image configuration. */
    CONFIG,

    /** The OCI 1.1 referrers (signatures, SBOMs, attached artifacts) of the manifest. */
    REFERRERS,

    /** Everything the CLI's inspect view shows ([InspectResult.View]): manifest tree, layers, history, attestations. */
    VIEW,
}

/**
 * Inspects [image] (a registry reference or an image archive) in [mode]. [platform] selects one platform of a
 * multi-platform image (default: the current platform); [noTags] skips listing the repository's tags.
 */
internal data class InspectRequest(
    val image: String,
    val mode: InspectMode = InspectMode.SUMMARY,
    val platform: String? = null,
    val noTags: Boolean = false,
    val access: RegistryAccess = RegistryAccess(),
    /** Estimates the uncompressed size of every layer of the view from a few bytes of each blob. */
    val uncompressedSize: Boolean = false,
)

/** What `inspect` found, one kind per [InspectMode]. */
internal sealed interface InspectResult {
    /** Skopeo's `inspect` JSON. */
    data class Summary(val output: InspectOutput) : InspectResult

    /** A manifest digest. */
    data class DigestOnly(val digest: String) : InspectResult

    /** The raw JSON of a manifest. */
    data class RawManifest(val json: String) : InspectResult

    /** The raw JSON of an image configuration. */
    data class RawConfig(val json: String) : InspectResult

    /** The referrers of a manifest. */
    data class Referrers(val output: ReferrersOutput) : InspectResult

    /** The data of the CLI's inspect view. */
    data class View(val data: InspectViewData) : InspectResult
}

/** Inspects the image of [request], reporting its steps to [progress]. */
internal suspend fun inspectImage(request: InspectRequest, progress: OperationProgress = OperationProgress.None): InspectResult {
    val selected = request.platform?.let(::parsePlatform)
    return when (val target = parseImageLocation(request.image)) {
        is ImageLocation.RegistryRefLoc -> createClient(request.access, listOf(target.reference.registry)).use { client ->
            RegistryInspection(client, request, selected, progress).inspect(target.reference)
        }

        is ImageLocation.Archive -> {
            progress.step("Reading ${request.image}")
            inspectArchive(target, request, selected)
        }

        is ImageLocation.OciDir, is ImageLocation.DockerDaemonLoc, is ImageLocation.DirLoc -> {
            progress.step("Reading ${request.image}")
            inspectLocal(target, request, selected)
        }
    }
}

private class RegistryInspection(
    private val client: SuspendingRegistryClient,
    private val request: InspectRequest,
    private val selected: Platform?,
    private val progress: OperationProgress,
) {
    private val mode = request.mode

    suspend fun inspect(reference: ImageReference): InspectResult {
        progress.step("Resolving ${request.image}")
        // the manifest the reference points to: an index, an image manifest, or an artifact that is no image
        val directManifest = runCatchingUnlessCancelled { client.manifest(reference) }.getOrNull()
        (directManifest?.parsed as? ImageManifest)?.let { manifest ->
            nonImageError(manifest, reference.repositoryRef.toString(), reference.toString())?.let { throw OperationFailedException(it) }
        }
        if (mode == InspectMode.RAW && selected == null) {
            // the manifest the reference points to, like skopeo: the index of a multi-platform image
            return InspectResult.RawManifest((directManifest ?: client.manifest(reference)).text())
        }
        val resolved = if (selected != null) client.images().resolve(reference, selected) else client.images().resolve(reference)
        special(reference, resolved)?.let { return it }

        val tags = if (request.noTags) {
            emptyList()
        } else {
            progress.step("Listing the tags of ${reference.repositoryRef}")
            runCatchingUnlessCancelled { sortTagsNewestFirst(client.tags(reference.repositoryRef)) }.getOrDefault(emptyList())
        }
        // the view lists version tags; Skopeo's summary keeps every tag like `skopeo inspect`
        val (attachedTags, versionTags) = tags.partition(::isAttachedTag)
        val manifest = resolved.manifest.parsed as ImageManifest
        val config = resolved.config.parsed
        if (mode == InspectMode.SUMMARY) {
            val output = buildInspectOutput(
                name = reference.repositoryRef.toString(),
                digest = resolved.digest,
                manifest = manifest,
                config = config,
                repoTags = tags,
            )
            return InspectResult.Summary(output)
        }
        progress.step("Looking for attestations")
        val topLevel = directManifest ?: runCatchingUnlessCancelled { client.manifest(reference) }.getOrNull()
        val index = topLevel?.parsed as? ImageIndex
        val platformRows = index?.manifests.orEmpty().map { desc -> platformRow(reference, desc) }
        val subjects = listOf(topLevel?.digest ?: resolved.digest, resolved.manifestDigest).distinct()
        val view = buildViewData(
            repository = reference.repositoryRef.toString(),
            reference = reference.familiarString,
            digest = (topLevel?.digest ?: resolved.digest).toString(),
            selectedManifestDigest = resolved.manifest.digest.toString(),
            isIndex = index != null,
            mediaType = (topLevel?.mediaType ?: manifest.mediaType).orEmpty(),
            platformSelection = if (selected != null) "selected via --platform" else "auto-selected",
            manifest = manifest,
            config = config,
            repoTags = versionTags,
            platforms = platformRows,
            annotations = (index?.annotations.orEmpty()) + manifest.annotations,
            attestations = referrerAttestations(reference.repositoryRef, subjects),
            platform = resolved.platform,
        ).copy(hiddenTagCount = attachedTags.size)
        if (!request.uncompressedSize) return InspectResult.View(view)
        progress.step("Measuring the uncompressed sizes")
        val repository = reference.repositoryRef
        return InspectResult.View(
            view.withUncompressedSizes(manifest.layers) { layer, offset, length ->
                client.blocking.blobRange(repository, layer, offset, length.toLong()).use { it.readNBytes(length) }
            },
        )
    }

    /** The result of the modes that need neither tags nor the view, `null` for [InspectMode.SUMMARY] and [InspectMode.VIEW]. */
    private suspend fun special(reference: ImageReference, resolved: ResolvedImage): InspectResult? = when (mode) {
        InspectMode.DIGEST -> InspectResult.DigestOnly(resolved.digest.toString())

        // a platform asks about that platform's manifest, which per-platform signatures and SBOMs refer to
        InspectMode.REFERRERS -> referrers(reference.repositoryRef, if (selected != null) resolved.manifestDigest else resolved.digest)

        InspectMode.RAW -> InspectResult.RawManifest(resolved.manifest.text())

        InspectMode.CONFIG -> InspectResult.RawConfig(resolved.config.text())

        InspectMode.SUMMARY, InspectMode.VIEW -> null
    }

    private suspend fun referrers(repository: RepositoryRef, subject: Digest): InspectResult.Referrers {
        val entries = client.referrers(repository, subject).map { ref ->
            ReferrerEntry(ref.digest.toString(), ref.mediaType, ref.size, ref.artifactType, ref.annotations)
        }
        return InspectResult.Referrers(ReferrersOutput(subject.toString(), entries))
    }

    /**
     * Best effort: the attestations and SBOMs attached as OCI 1.1 referrers to the manifests [subjects] (the index and
     * the selected platform manifest), at most [MAX_REFERRERS_SHOWN] referrers. A registry that cannot list referrers,
     * or a referrer that cannot be read, shows nothing instead of failing the inspect.
     */
    private suspend fun referrerAttestations(repository: RepositoryRef, subjects: List<Digest>): List<AttestationBlob> {
        val referrers = subjects
            .flatMap { subject -> runCatchingUnlessCancelled { client.referrers(repository, subject) }.getOrDefault(emptyList()) }
            .distinctBy { it.digest }
            .take(MAX_REFERRERS_SHOWN)
        return referrers.flatMap { referrer ->
            runCatchingUnlessCancelled {
                val manifest = client.manifest(repository.withDigest(referrer.digest)).parsed as? ImageManifest
                manifest?.let { manifestAttestationBlobs(it) }.orEmpty()
            }.getOrDefault(emptyList())
        }
    }

    private suspend fun platformRow(reference: ImageReference, desc: Descriptor): PlatformRow {
        val media = if (isAttestationEntry(desc)) {
            val attManifest = runCatchingUnlessCancelled {
                client.manifest(reference.repositoryRef.withDigest(desc.digest)).parsed as? ImageManifest
            }.getOrNull()
            val kinds = attManifest?.layers?.map { layer ->
                classifyAttestation(layer.annotations["in-toto.io/predicate-type"], layer.mediaType, attManifest.artifactType)
            }?.distinct().orEmpty()
            val label = if (kinds.isNotEmpty()) "BuildKit attestation (${kinds.joinToString(", ")})" else "BuildKit attestation"
            return PlatformRow(platformLabel(desc), desc.digest.toString(), desc.size, label, kinds)
        } else {
            desc.mediaType
        }
        return PlatformRow(platformLabel(desc), desc.digest.toString(), desc.size, media)
    }

    private fun manifestAttestationBlobs(manifest: ImageManifest): List<AttestationBlob> = manifest.layers.map { layer ->
        val pred = layer.annotations["in-toto.io/predicate-type"]
        AttestationBlob(
            kind = classifyAttestation(pred, layer.mediaType, manifest.artifactType),
            mediaType = layer.mediaType,
            predicateType = pred,
            digest = layer.digest.toString(),
        )
    }
}

private suspend fun inspectArchive(target: ImageLocation.Archive, request: InspectRequest, selected: Platform?): InspectResult {
    // an archive has no registry to ask for referrers
    if (request.mode == InspectMode.REFERRERS) throw InvalidRequestException("--referrers needs a registry image, not an archive")
    val path = target.path
    val archive = openArchive(path, { SuspendingImageArchive.open(it) }, { SuspendingImageArchive.open(it) })
    return archive.use { opened ->
        val image = if (target.tag != null) opened.image(target.tag) else opened.image()
        val meta = if (selected != null) opened.metadata(image, selected) else opened.metadata(image)
        // like the registry view: the digest is the index's, the manifest tree lists its entries
        val topLevel = meta.index ?: meta.manifest
        val index = meta.index?.parsed as? ImageIndex
        val name = image.reference?.repositoryRef?.toString() ?: path.toString()
        nonImageError(meta.imageManifest, name)?.let { throw OperationFailedException(it) }
        when (request.mode) {
            InspectMode.DIGEST -> InspectResult.DigestOnly(topLevel.digest.toString())

            InspectMode.RAW -> InspectResult.RawManifest(if (selected != null) meta.manifest.text() else topLevel.text())

            InspectMode.CONFIG -> InspectResult.RawConfig(meta.config.text())

            InspectMode.REFERRERS -> error("unreachable")

            InspectMode.SUMMARY -> InspectResult.Summary(
                buildInspectOutput(
                    name = image.reference?.repositoryRef?.toString() ?: path.toString(),
                    digest = topLevel.digest,
                    manifest = meta.imageManifest,
                    config = meta.config.parsed,
                    repoTags = meta.repoTags,
                ),
            )

            InspectMode.VIEW -> {
                val manifest = meta.imageManifest
                InspectResult.View(
                    buildViewData(
                        repository = image.reference?.repositoryRef?.toString() ?: path.toString(),
                        reference = image.reference?.familiarString ?: path.toString(),
                        digest = topLevel.digest.toString(),
                        selectedManifestDigest = meta.manifest.digest.toString(),
                        isIndex = index != null,
                        mediaType = topLevel.mediaType,
                        platformSelection = if (selected != null) "selected via --platform" else "auto-selected",
                        manifest = manifest,
                        config = meta.config.parsed,
                        repoTags = meta.repoTags,
                        platforms = index?.manifests.orEmpty().map(::archivePlatformRow),
                        annotations = index?.annotations.orEmpty() + manifest.annotations,
                        platform = meta.platform,
                    ),
                )
            }
        }
    }
}

/** A row of the manifest tree for index entry [desc] of an archive, which has no attestation kinds to look up. */
internal fun archivePlatformRow(desc: Descriptor): PlatformRow = PlatformRow(
    platformLabel(desc),
    desc.digest.toString(),
    desc.size,
    if (isAttestationEntry(desc)) "BuildKit attestation" else desc.mediaType,
)

private fun isAttestationEntry(desc: Descriptor): Boolean = desc.annotations["vnd.docker.reference.type"] == "attestation-manifest" ||
    (desc.platform?.os == "unknown" && desc.platform?.architecture == "unknown")

private fun platformLabel(desc: Descriptor): String = if (isAttestationEntry(desc)) {
    val refDigest = desc.annotations["vnd.docker.reference.digest"]?.removePrefix("sha256:")?.take(12)
    if (refDigest != null) "attestation ($refDigest)" else "attestation"
} else {
    // Windows images name one os/architecture per OS build: the os.version tells them apart
    desc.platform?.let {
        "${it.os}/${it.architecture}${it.variant?.let { v -> "/$v" }.orEmpty()}" + it.osVersion?.let { v -> " ($v)" }.orEmpty()
    }
        ?: "unknown"
}

@Suppress("LongParameterList") // every field the inspect view shows
internal fun buildViewData(
    repository: String,
    reference: String,
    digest: String,
    selectedManifestDigest: String,
    isIndex: Boolean,
    mediaType: String,
    platformSelection: String,
    manifest: ImageManifest,
    config: ImageConfig,
    repoTags: List<String>,
    platforms: List<PlatformRow>,
    annotations: Map<String, String>,
    attestations: List<AttestationBlob> = emptyList(),
    platform: Platform? = null,
): InspectViewData {
    val container = config.config
    return InspectViewData(
        repository = repository,
        reference = reference,
        digest = digest,
        selectedManifestDigest = selectedManifestDigest,
        isIndex = isIndex,
        mediaType = mediaType,
        configDigest = manifest.config.digest.toString(),
        configSizeBytes = manifest.config.size,
        architecture = config.architecture,
        os = config.os,
        // a config without a variant (classic builders) takes the index entry's
        variant = config.variant ?: platform?.takeIf { it.os == config.os && it.architecture == config.architecture }?.variant,
        platformSelection = platformSelection,
        created = config.created.orEmpty(),
        totalSizeBytes = manifest.config.size + manifest.layers.sumOf { it.size },
        layers = manifest.layers.mapIndexed { idx, layer -> LayerRow(idx + 1, layer.digest.toString(), layer.mediaType, layer.size) },
        history = config.history.mapIndexed { idx, h -> HistoryRow(idx + 1, h.created.orEmpty(), h.emptyLayer, h.createdBy.orEmpty()) },
        repoTags = repoTags,
        platforms = platforms,
        labels = container?.labels.orEmpty(),
        annotations = annotations,
        env = container?.env.orEmpty(),
        entrypoint = container?.entrypoint.orEmpty(),
        cmd = container?.cmd.orEmpty(),
        workingDir = container?.workingDir,
        user = container?.user,
        exposedPorts = container?.exposedPorts?.sorted().orEmpty(),
        author = config.author,
        volumes = container?.volumes?.sorted().orEmpty(),
        stopSignal = container?.stopSignal,
        healthcheck = container?.healthcheck?.test.orEmpty(),
        attestations = attestations,
    )
}

/** The config media types of runnable images (OCI and Docker). */
private val IMAGE_CONFIG_MEDIA_TYPES = setOf(
    "application/vnd.oci.image.config.v1+json",
    "application/vnd.docker.container.image.v1+json",
)

/** Whether [mediaType] is a filesystem layer (OCI, Docker, foreign or non-distributable), not an attestation payload. */
private fun isFilesystemLayer(mediaType: String): Boolean = "image.layer" in mediaType || "image.rootfs" in mediaType

/**
 * Why [manifest] is no image that `inspect` shows, `null` for an image. An image has an image config and only
 * filesystem layers; anything else is an artifact: a BuildKit or in-toto attestation (pointing to `kirc artifact sbom`
 * or `kirc artifact provenance` by its kinds), a cosign signature or Sigstore bundle (pointing to `kirc verify`), or any
 * other OCI artifact such as a Helm chart (pointing to `kirc artifact show`). [repository] names the image in the
 * hints; an artifact with a `subject` names that digest. [reference] is the artifact as the user named it.
 */
internal fun nonImageError(manifest: ImageManifest, repository: String, reference: String = repository): String? {
    // an image may name its config media type as its artifact type (the OCI image spec allows it, cgr.dev does)
    val image = (manifest.artifactType == null || manifest.artifactType in IMAGE_CONFIG_MEDIA_TYPES) &&
        manifest.config.mediaType in IMAGE_CONFIG_MEDIA_TYPES &&
        manifest.layers.all { isFilesystemLayer(it.mediaType) && "in-toto.io/predicate-type" !in it.annotations }
    if (image) return null
    val target = manifest.subject?.let { "$repository@${it.digest}" } ?: "$repository:TAG"
    val kinds = manifest.layers
        .map { classifyAttestation(it.annotations["in-toto.io/predicate-type"], it.mediaType, manifest.artifactType) }
        .distinct()
    val hints = buildList {
        if ("sbom" in kinds) add("kirc artifact sbom $target")
        if ("provenance" in kinds) add("kirc artifact provenance $target")
    }
    return when {
        hints.isNotEmpty() -> "not an image: this is an attestation (${kinds.joinToString(", ")})\n" +
            "hint: ${hints.joinToString(" / ")}"

        "signature" in kinds -> "not an image: this is a signature (cosign / Sigstore)\nhint: kirc verify $target"

        else -> {
            val type = manifest.artifactType ?: manifest.config.mediaType
            "not an image: this is an artifact (${artifactKind(manifest).label}, $type)\nhint: kirc artifact show $reference"
        }
    }
}

private const val MAX_REFERRERS_SHOWN = 16
