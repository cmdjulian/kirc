package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.KircException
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

internal class InspectCommand : CoreSuspendingCliktCommand(name = "inspect") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("inspect")
    private val jsonOutput: Boolean by option("--json", help = "Output Skopeo-compatible JSON").flag()
    private val plain: Boolean by option("--plain", help = "Output plain key-value lines").flag()
    private val raw: Boolean by option(
        "--raw",
        help = "Output the raw JSON of the manifest the image points to (the index of a multi-platform image; with --platform, " +
            "that platform's manifest)",
    ).flag()
    private val configOnly: Boolean by option("--config", help = "Output raw image configuration JSON").flag()
    private val digestOnly: Boolean by option(
        "--digest",
        help = "Print only the digest of the manifest the image points to (the index of a multi-platform image)",
    ).flag()
    private val referrersOnly: Boolean by option(
        "--referrers",
        help = "List the OCI 1.1 referrers (signatures, SBOMs, attached artifacts) of the manifest as JSON",
    ).flag()
    private val noTags: Boolean by option("-n", "--no-tags", help = "Do not list repository tags").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to inspect")

    override fun help(context: Context): String = "Inspect low-level information about an image."

    override fun helpEpilog(context: Context): String = """
        |**Locations:**
        |
        || Prefix / Syntax | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || *.tar / archive: | Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst, or - for stdin) | alpine.tar.gz |
    """.trimMargin()

    override suspend fun run() {
        val effectiveJson = jsonOutput || globalConfig().json
        if (listOf(effectiveJson, plain, raw, configOnly, digestOnly, referrersOnly).count { it } > 1) {
            throw UsageError("--json, --plain, --raw, --config, --digest, and --referrers exclude each other")
        }
        val selected = platform.selectedPlatform()
        when (val target = parseImageLocation(targetRaw)) {
            is ImageLocation.RegistryRefLoc -> inspectRegistry(target, selected, effectiveJson)
            is ImageLocation.Archive -> inspectArchive(target, selected, effectiveJson)
            else -> throw UsageError("inspect currently supports registry and archive targets")
        }
    }

    private suspend fun inspectRegistry(target: ImageLocation.RegistryRefLoc, selected: Platform?, effectiveJson: Boolean) {
        createClient(auth, tls, listOf(target.reference.registry)).use { client ->
            val directManifest = if (target.reference.digest != null) {
                runCatchingUnlessCancelled { client.manifest(target.reference) }.getOrNull()
            } else {
                null
            }
            val directImageManifest = directManifest?.parsed as? ImageManifest
            if (directManifest != null && directImageManifest != null && isAttestationOrArtifactManifest(directImageManifest)) {
                renderDirectAttestation(client, target.reference, directManifest, directImageManifest, effectiveJson)
                return
            }
            if (raw && selected == null) {
                // the manifest the reference points to, like skopeo: the index of a multi-platform image
                println((directManifest ?: client.manifest(target.reference)).text())
                return
            }
            val resolved = if (selected != null) {
                client.images().resolve(target.reference, selected)
            } else {
                client.images().resolve(target.reference)
            }
            if (printRegistrySpecialOutput(client, target.reference, resolved, selected)) return

            val tags = if (noTags) {
                emptyList()
            } else {
                runCatchingUnlessCancelled { sortTagsNewestFirst(client.tags(target.reference.repositoryRef)) }.getOrDefault(emptyList())
            }
            val manifest = resolved.manifest.parsed as ImageManifest
            val config = resolved.config.parsed
            if (effectiveJson) {
                val output = buildInspectOutput(
                    name = target.reference.repositoryRef.toString(),
                    digest = resolved.digest,
                    manifest = manifest,
                    config = config,
                    repoTags = tags,
                )
                println(CliJson.encodeToString(InspectOutput.serializer(), output))
                return
            }
            val topLevel = directManifest ?: runCatchingUnlessCancelled { client.manifest(target.reference) }.getOrNull()
            val index = topLevel?.parsed as? ImageIndex
            val platformRows = index?.manifests.orEmpty().map { desc -> buildPlatformRow(client, target.reference, desc) }
            val annotations = (index?.annotations.orEmpty()) + manifest.annotations
            val platformSelection = if (selected != null) "selected via --platform" else "auto-selected"
            val subjects = listOf(topLevel?.digest ?: resolved.digest, resolved.manifestDigest).distinct()
            val attestations = fetchReferrerAttestations(client, target.reference.repositoryRef, subjects)
            val viewData = buildViewData(
                repository = target.reference.repositoryRef.toString(),
                reference = target.reference.familiarString,
                digest = (topLevel?.digest ?: resolved.digest).toString(),
                selectedManifestDigest = resolved.manifest.digest.toString(),
                isIndex = index != null,
                mediaType = (topLevel?.mediaType ?: manifest.mediaType).orEmpty(),
                platformSelection = platformSelection,
                manifest = manifest,
                config = config,
                repoTags = tags,
                platforms = platformRows,
                annotations = annotations,
                attestations = attestations,
                platform = resolved.platform,
            )
            if (plain) CliTables.renderInspectPlain(viewData) else CliTables.renderInspect(viewData)
        }
    }

    /**
     * Best effort: the attestations and SBOMs attached as OCI 1.1 referrers to the manifests [subjects] (the index and
     * the selected platform manifest), at most [MAX_REFERRERS_SHOWN] referrers. A registry that cannot list referrers,
     * or a referrer that cannot be read, shows nothing instead of failing the inspect.
     */
    private suspend fun fetchReferrerAttestations(
        client: SuspendingRegistryClient,
        repository: RepositoryRef,
        subjects: List<Digest>,
    ): List<AttestationBlob> {
        val referrers = subjects
            .flatMap { subject -> runCatchingUnlessCancelled { client.referrers(repository, subject) }.getOrDefault(emptyList()) }
            .distinctBy { it.digest }
            .take(MAX_REFERRERS_SHOWN)
        return referrers.flatMap { referrer ->
            runCatchingUnlessCancelled {
                val manifest = client.manifest(repository.withDigest(referrer.digest)).parsed as? ImageManifest
                manifest?.let { fetchManifestAttestationBlobs(client, repository, it) }.orEmpty()
            }.getOrDefault(emptyList())
        }
    }

    private suspend fun renderDirectAttestation(
        client: SuspendingRegistryClient,
        reference: ImageReference,
        directManifest: ManifestResponse,
        directImageManifest: ImageManifest,
        effectiveJson: Boolean,
    ) {
        val repository = reference.repositoryRef
        when {
            digestOnly -> println(directManifest.digest)

            raw -> println(directManifest.text())

            configOnly -> println(fetchConfig(client, repository, directImageManifest.config).text())

            referrersOnly -> printReferrers(client, repository, directManifest.digest)

            effectiveJson -> {
                // an artifact's config is often the empty `{}`, which has no platform
                val configBytes = fetchConfig(client, repository, directImageManifest.config).bytes()
                val config = runCatching { ImageConfig.parse(configBytes) }.getOrElse { ImageConfig() }
                val output = buildInspectOutput(
                    name = repository.toString(),
                    digest = directManifest.digest,
                    manifest = directImageManifest,
                    config = config,
                    repoTags = emptyList(),
                )
                println(CliJson.encodeToString(InspectOutput.serializer(), output))
            }

            else -> renderAttestationTable(client, reference, directManifest, directImageManifest)
        }
    }

    private suspend fun renderAttestationTable(
        client: SuspendingRegistryClient,
        reference: ImageReference,
        directManifest: ManifestResponse,
        directImageManifest: ImageManifest,
    ) {
        val attBlobs = fetchManifestAttestationBlobs(client, reference.repositoryRef, directImageManifest)
        val viewData = buildViewData(
            repository = reference.repositoryRef.toString(),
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
            attestations = attBlobs,
            isAttestationOnly = true,
        )
        if (plain) CliTables.renderInspectPlain(viewData) else CliTables.renderInspect(viewData)
    }

    private suspend fun printRegistrySpecialOutput(
        client: SuspendingRegistryClient,
        reference: ImageReference,
        resolved: ResolvedImage,
        selected: Platform?,
    ): Boolean {
        when {
            digestOnly -> println(resolved.digest)

            // --platform asks about that platform's manifest, which per-platform signatures and SBOMs refer to
            referrersOnly -> printReferrers(
                client,
                reference.repositoryRef,
                if (selected != null) resolved.manifestDigest else resolved.digest,
            )

            raw -> println(resolved.manifest.text())

            configOnly -> println(resolved.config.text())

            else -> return false
        }
        return true
    }

    private suspend fun printReferrers(client: SuspendingRegistryClient, repository: RepositoryRef, subject: Digest) {
        val entries = client.referrers(repository, subject).map { ref ->
            ReferrerEntry(ref.digest.toString(), ref.mediaType, ref.size, ref.artifactType, ref.annotations)
        }
        println(CliJson.encodeToString(ReferrersOutput.serializer(), ReferrersOutput(subject.toString(), entries)))
    }

    /**
     * The config [descriptor] of an artifact, read like the library reads image configs: embedded data if present, else
     * at most [ManifestResponse.MAX_SIZE] bytes of the blob, verified against the digest.
     *
     * @throws InvalidManifestException if the descriptor claims or the registry sends more than the limit
     */
    private suspend fun fetchConfig(client: SuspendingRegistryClient, repository: RepositoryRef, descriptor: Descriptor): ConfigResponse {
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

    private suspend fun buildPlatformRow(client: SuspendingRegistryClient, reference: ImageReference, desc: Descriptor): PlatformRow {
        val isAttestation = isAttestationEntry(desc)
        val plat = platformLabel(desc)
        val media = if (isAttestation) {
            val attManifest = runCatchingUnlessCancelled {
                client.manifest(reference.repositoryRef.withDigest(desc.digest)).parsed as? ImageManifest
            }.getOrNull()
            if (attManifest != null) {
                val kinds = attManifest.layers.map { layer ->
                    classifyAttestation(
                        layer.annotations["in-toto.io/predicate-type"],
                        layer.mediaType,
                        attManifest.artifactType,
                    )
                }.distinct()
                if (kinds.isNotEmpty()) "BuildKit attestation (${kinds.joinToString(", ")})" else "BuildKit attestation"
            } else {
                "BuildKit attestation"
            }
        } else {
            desc.mediaType
        }
        return PlatformRow(plat, desc.digest.toString(), desc.size, media)
    }

    /** A row of the manifest tree for index entry [desc] of an archive, which has no attestation kinds to look up. */
    private fun archivePlatformRow(desc: Descriptor): PlatformRow = PlatformRow(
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

    private suspend fun inspectArchive(target: ImageLocation.Archive, selected: Platform?, effectiveJson: Boolean) {
        // an archive has no registry to ask for referrers
        if (referrersOnly) throw UsageError("--referrers needs a registry image, not an archive")
        val path = target.path
        val tag = target.tag
        val archive = openArchive(path, { SuspendingImageArchive.open(it) }, { SuspendingImageArchive.open(it) })
        archive.use { opened ->
            val image = if (tag != null) opened.image(tag) else opened.image()
            val meta = if (selected != null) opened.metadata(image, selected) else opened.metadata(image)
            // like the registry view: the digest is the index's, the manifest tree lists its entries
            val topLevel = meta.index ?: meta.manifest
            val index = meta.index?.parsed as? ImageIndex
            when {
                digestOnly -> println(topLevel.digest)

                raw -> println(if (selected != null) meta.manifest.text() else topLevel.text())

                configOnly -> println(meta.config.text())

                effectiveJson -> {
                    val manifest = meta.imageManifest
                    val output = buildInspectOutput(
                        name = image.reference?.repositoryRef?.toString() ?: path.toString(),
                        digest = topLevel.digest,
                        manifest = manifest,
                        config = meta.config.parsed,
                        repoTags = meta.repoTags,
                    )
                    println(CliJson.encodeToString(InspectOutput.serializer(), output))
                }

                else -> {
                    val manifest = meta.imageManifest
                    val platformSelection = if (selected != null) "selected via --platform" else "auto-selected"
                    val viewData = buildViewData(
                        repository = image.reference?.repositoryRef?.toString() ?: path.toString(),
                        reference = image.reference?.familiarString ?: path.toString(),
                        digest = topLevel.digest.toString(),
                        selectedManifestDigest = meta.manifest.digest.toString(),
                        isIndex = index != null,
                        mediaType = topLevel.mediaType,
                        platformSelection = platformSelection,
                        manifest = manifest,
                        config = meta.config.parsed,
                        repoTags = meta.repoTags,
                        platforms = index?.manifests.orEmpty().map(::archivePlatformRow),
                        annotations = index?.annotations.orEmpty() + manifest.annotations,
                        platform = meta.platform,
                    )
                    if (plain) CliTables.renderInspectPlain(viewData) else CliTables.renderInspect(viewData)
                }
            }
        }
    }

    @Suppress("LongParameterList") // every field the inspect view shows
    private fun buildViewData(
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
        val layers = manifest.layers.mapIndexed { idx, layer ->
            LayerRow(idx + 1, layer.digest.toString(), layer.mediaType, layer.size)
        }
        val history = config.history.mapIndexed { idx, h ->
            HistoryRow(idx + 1, h.created.orEmpty(), h.emptyLayer, h.createdBy.orEmpty())
        }
        val totalSize = manifest.config.size + manifest.layers.sumOf { it.size }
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
            totalSizeBytes = totalSize,
            layers = layers,
            history = history,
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

    private suspend fun fetchManifestAttestationBlobs(
        client: SuspendingRegistryClient,
        repo: RepositoryRef,
        manifest: ImageManifest,
    ): List<AttestationBlob> = manifest.layers.map { layer ->
        val pred = layer.annotations["in-toto.io/predicate-type"]
        val media = layer.mediaType
        val kind = classifyAttestation(pred, media, manifest.artifactType)
        val jsonContent = if (isJsonAttestationBlob(kind, layer.size, media, pred)) {
            fetchTextBlob(client, repo, layer.digest, layer.size)
        } else {
            null
        }
        AttestationBlob(kind = kind, mediaType = media, predicateType = pred, digest = layer.digest.toString(), jsonContent = jsonContent)
    }

    private fun isJsonAttestationBlob(kind: String, layerSize: Long, media: String, predicateType: String?): Boolean {
        if (kind == "cache" || layerSize !in 1..MAX_ATTESTATION_BYTES) return false
        return media.contains("json") || media.contains("in-toto") || predicateType != null
    }

    /**
     * The JSON text of blob [digest], read only up to [size] (the descriptor's size, at most [MAX_ATTESTATION_BYTES]):
     * a blob that turns out longer is abandoned, not buffered, and `null` is returned, as for unreadable or non-JSON
     * blobs. Cancellation and errors propagate.
     */
    private suspend fun fetchTextBlob(client: SuspendingRegistryClient, repo: RepositoryRef, digest: Digest, size: Long): String? {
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

    /** An attestation blob is longer than its descriptor claims. */
    private class AttestationTooLargeException : IOException("attestation blob is larger than its descriptor")

    private companion object {
        private const val MAX_ATTESTATION_BYTES = 512L * 1024L
        private const val MAX_REFERRERS_SHOWN = 16
    }
}
