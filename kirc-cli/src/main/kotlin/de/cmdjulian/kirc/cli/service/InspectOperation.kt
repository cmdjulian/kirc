package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.KircException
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
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.IOException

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
    /** Leaves out the contents of attestations (an SBOM can be megabytes); their kinds are still listed. */
    val light: Boolean = false,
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

/** Inspects the image of [request]. */
internal suspend fun inspectImage(request: InspectRequest): InspectResult {
    val selected = request.platform?.let(::parsePlatform)
    return when (val target = parseImageLocation(request.image)) {
        is ImageLocation.RegistryRefLoc -> createClient(request.access, listOf(target.reference.registry)).use { client ->
            RegistryInspection(client, request, selected).inspect(target.reference)
        }

        is ImageLocation.Archive -> inspectArchive(target, request, selected)

        is ImageLocation.OciDir, is ImageLocation.DockerDaemonLoc -> inspectLocal(target, request, selected)

        else -> throw InvalidRequestException("inspect supports registry images, archives, oci: layouts and docker-daemon: images")
    }
}

private class RegistryInspection(
    private val client: SuspendingRegistryClient,
    private val request: InspectRequest,
    private val selected: Platform?,
) {
    private val mode = request.mode

    suspend fun inspect(reference: ImageReference): InspectResult {
        val directManifest = if (reference.digest != null) {
            runCatchingUnlessCancelled { client.manifest(reference) }.getOrNull()
        } else {
            null
        }
        val directImageManifest = directManifest?.parsed as? ImageManifest
        if (directManifest != null && directImageManifest != null && isAttestationOrArtifactManifest(directImageManifest)) {
            return directAttestation(reference, directManifest, directImageManifest)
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
            runCatchingUnlessCancelled { sortTagsNewestFirst(client.tags(reference.repositoryRef)) }.getOrDefault(emptyList())
        }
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
            repoTags = tags,
            platforms = platformRows,
            annotations = (index?.annotations.orEmpty()) + manifest.annotations,
            attestations = referrerAttestations(reference.repositoryRef, subjects),
            platform = resolved.platform,
        )
        if (!request.uncompressedSize) return InspectResult.View(view)
        val repository = reference.repositoryRef
        return InspectResult.View(
            view.withUncompressedSizes(manifest.layers) { layer, offset, length ->
                client.blocking.blobRange(repository, layer.digest, offset, length.toLong()).use { it.readNBytes(length) }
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

    private suspend fun directAttestation(
        reference: ImageReference,
        directManifest: ManifestResponse,
        directImageManifest: ImageManifest,
    ): InspectResult {
        val repository = reference.repositoryRef
        return when (mode) {
            InspectMode.DIGEST -> InspectResult.DigestOnly(directManifest.digest.toString())

            InspectMode.RAW -> InspectResult.RawManifest(directManifest.text())

            InspectMode.CONFIG -> InspectResult.RawConfig(fetchConfig(repository, directImageManifest.config).text())

            InspectMode.REFERRERS -> referrers(repository, directManifest.digest)

            InspectMode.SUMMARY -> {
                // an artifact's config is often the empty `{}`, which has no platform
                val configBytes = fetchConfig(repository, directImageManifest.config).bytes()
                val config = runCatching { ImageConfig.parse(configBytes) }.getOrElse { ImageConfig() }
                InspectResult.Summary(
                    buildInspectOutput(
                        name = repository.toString(),
                        digest = directManifest.digest,
                        manifest = directImageManifest,
                        config = config,
                        repoTags = emptyList(),
                    ),
                )
            }

            InspectMode.VIEW -> InspectResult.View(
                buildViewData(
                    repository = repository.toString(),
                    reference = reference.familiarString,
                    digest = directManifest.digest.toString(),
                    selectedManifestDigest = directManifest.digest.toString(),
                    isIndex = false,
                    mediaType = directManifest.mediaType,
                    platformSelection = "attestation / artifact",
                    manifest = directImageManifest,
                    config = ImageConfig(architecture = "unknown", os = "unknown"),
                    repoTags = emptyList(),
                    platforms = emptyList(),
                    annotations = directImageManifest.annotations,
                    attestations = manifestAttestationBlobs(repository, directImageManifest),
                    isAttestationOnly = true,
                ),
            )
        }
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
                manifest?.let { manifestAttestationBlobs(repository, it) }.orEmpty()
            }.getOrDefault(emptyList())
        }
    }

    /**
     * The config [descriptor] of an artifact, read like the library reads image configs: embedded data if present, else
     * at most [ManifestResponse.MAX_SIZE] bytes of the blob, verified against the digest.
     *
     * @throws InvalidManifestException if the descriptor claims or the registry sends more than the limit
     */
    private suspend fun fetchConfig(repository: RepositoryRef, descriptor: Descriptor): ConfigResponse {
        descriptor.decodeData()?.let { return ConfigResponse(it, descriptor.digest) }
        if (descriptor.size > ManifestResponse.MAX_SIZE) {
            throw InvalidManifestException(
                "config ${descriptor.digest} too large: ${descriptor.size} bytes, at most ${ManifestResponse.MAX_SIZE} are allowed",
            )
        }
        // reading one byte past the limit lets ConfigResponse reject an oversized blob without buffering all of it
        val bytes = client.blob(repository, descriptor.digest) { it.readNBytes(ManifestResponse.MAX_SIZE + 1) }
        return ConfigResponse(bytes, descriptor.digest)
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

    private suspend fun manifestAttestationBlobs(repo: RepositoryRef, manifest: ImageManifest): List<AttestationBlob> =
        manifest.layers.map { layer ->
            val pred = layer.annotations["in-toto.io/predicate-type"]
            val media = layer.mediaType
            val kind = classifyAttestation(pred, media, manifest.artifactType)
            val isJson = isJsonAttestationBlob(kind, layer.size, media, pred)
            val jsonContent = if (isJson && !request.light) fetchTextBlob(repo, layer.digest, layer.size) else null
            AttestationBlob(
                kind = kind,
                mediaType = media,
                predicateType = pred,
                digest = layer.digest.toString(),
                jsonContent = jsonContent,
            )
        }

    /**
     * The JSON text of blob [digest], read only up to [size] (the descriptor's size, at most [MAX_ATTESTATION_BYTES]):
     * a blob that turns out longer is abandoned, not buffered, and `null` is returned, as for unreadable or non-JSON
     * blobs. Cancellation and errors propagate.
     */
    private suspend fun fetchTextBlob(repo: RepositoryRef, digest: Digest, size: Long): String? {
        val bytes = try {
            client.blob(repo, digest) { input ->
                val head = input.readNBytes(Math.toIntExact(size) + 1)
                // throwing aborts the download instead of reading and verifying the rest
                if (head.size > size) throw AttestationTooLargeException()
                head
            }
        } catch (_: KircException) {
            return null
        } catch (_: IOException) {
            // also the AttestationTooLargeException thrown above
            return null
        }
        val text = bytes.decodeToString().trim()
        return text.takeIf { it.startsWith("{") || it.startsWith("[") }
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
    desc.platform?.let { "${it.os}/${it.architecture}${it.variant?.let { v -> "/$v" }.orEmpty()}" } ?: "unknown"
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
    isAttestationOnly: Boolean = false,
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
        isAttestationOnly = isAttestationOnly,
    )
}

private fun isAttestationOrArtifactManifest(manifest: ImageManifest): Boolean = manifest.artifactType != null ||
    manifest.config.mediaType == "application/vnd.oci.empty.v1+json" ||
    manifest.layers.any {
        it.annotations.containsKey("in-toto.io/predicate-type") ||
            it.mediaType.contains("in-toto") ||
            it.mediaType.contains("spdx") ||
            it.mediaType.contains("cyclonedx") ||
            it.mediaType.contains("buildkit")
    }

private fun isJsonAttestationBlob(kind: String, layerSize: Long, media: String, predicateType: String?): Boolean {
    if (kind == "cache" || layerSize !in 1..MAX_ATTESTATION_BYTES) return false
    return media.contains("json") || media.contains("in-toto") || predicateType != null
}

/** An attestation blob is longer than its descriptor claims. */
private class AttestationTooLargeException : IOException("attestation blob is larger than its descriptor")

private const val MAX_ATTESTATION_BYTES = 512L * 1024L
private const val MAX_REFERRERS_SHOWN = 16
