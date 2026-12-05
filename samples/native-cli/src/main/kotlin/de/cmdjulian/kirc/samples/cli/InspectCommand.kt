package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.ByteArrayOutputStream

internal class InspectCommand : CoreSuspendingCliktCommand(name = "inspect") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions()
    private val jsonOutput: Boolean by option("--json", help = "Output Skopeo-compatible JSON").flag()
    private val plain: Boolean by option("--plain", help = "Output plain key-value lines").flag()
    private val raw: Boolean by option("--raw", help = "Output raw manifest JSON").flag()
    private val configOnly: Boolean by option("--config", help = "Output raw image configuration JSON").flag()
    private val digestOnly: Boolean by option("--digest", help = "Print only the manifest sha256 digest").flag()
    private val referrersOnly: Boolean by option("--referrers", help = "List OCI 1.1 referrers and BuildKit attestations").flag()
    private val noTags: Boolean by option("-n", "--no-tags", help = "Do not list repository tags").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to inspect")

    override fun help(context: Context): String = "Inspect low-level information about an image."

    override fun helpEpilog(context: Context): String = """
        |**Transports:**
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || oci-archive: | OCI archive (.tar, .tar.gz, .tar.zst, or - for stdin) | oci-archive:alpine.tar.zst |
        || docker-archive: | Docker archive (.tar, .tar.gz, .tar.zst, or - for stdin) | docker-archive:alpine.tar.gz |
    """.trimMargin()

    override suspend fun run() {
        if (listOf(jsonOutput, plain, raw, configOnly, digestOnly, referrersOnly).count { it } > 1) {
            throw UsageError("--json, --plain, --raw, --config, --digest, and --referrers exclude each other")
        }
        val selected = platform.selectedPlatform()
        when (val target = parseImageLocation(targetRaw)) {
            is ImageLocation.RegistryRefLoc -> createClient(auth, tls.verifyTls).use { client ->
                val directManifest = if (target.reference.digest != null) {
                    runCatching { client.manifest(target.reference) }.getOrNull()
                } else {
                    null
                }
                val directImageManifest = directManifest?.parsed as? ImageManifest
                if (directManifest != null && directImageManifest != null && isAttestationOrArtifactManifest(directImageManifest)) {
                    if (digestOnly) {
                        println(directManifest.digest)
                        return
                    }
                    if (raw) {
                        println(directManifest.text())
                        return
                    }
                    val attBlobs = fetchManifestAttestationBlobs(client, target.reference.repositoryRef, directImageManifest)
                    val viewData = buildViewData(
                        repository = target.reference.repositoryRef.toString(),
                        reference = target.reference.familiarString,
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
                    )
                    if (plain) CliTables.renderInspectPlain(viewData) else CliTables.renderInspect(viewData)
                    return
                }
                val resolved = if (selected != null) {
                    client.images().resolve(target.reference, selected)
                } else {
                    client.images().resolve(target.reference)
                }
                if (digestOnly) {
                    println(resolved.digest)
                    return
                }
                if (referrersOnly) {
                    val entries = client.referrers(target.reference.repositoryRef, resolved.digest).map { ref ->
                        ReferrerEntry(ref.digest.toString(), ref.mediaType, ref.size, ref.artifactType, ref.annotations)
                    }
                    println(CliJson.encodeToString(ReferrersOutput.serializer(), ReferrersOutput(resolved.digest.toString(), entries)))
                    return
                }
                if (raw) {
                    println(resolved.manifest.text())
                    return
                }
                if (configOnly) {
                    println(resolved.config.text())
                    return
                }
                val tags = if (noTags) {
                    emptyList()
                } else {
                    runCatching { sortTagsNewestFirst(client.tags(target.reference.repositoryRef)) }.getOrDefault(
                        emptyList(),
                    )
                }
                val manifest = resolved.manifest.parsed as ImageManifest
                val config = resolved.config.parsed
                if (jsonOutput) {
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
                val topLevel = directManifest ?: runCatching { client.manifest(target.reference) }.getOrNull()
                val index = topLevel?.parsed as? ImageIndex
                val collectedAttestations = mutableListOf<AttestationBlob>()
                val platformRows = index?.manifests.orEmpty().map { desc ->
                    val isAttestation = desc.annotations["vnd.docker.reference.type"] == "attestation-manifest" ||
                        (desc.platform?.os == "unknown" && desc.platform?.architecture == "unknown")
                    val plat = if (isAttestation) {
                        val refDigest = desc.annotations["vnd.docker.reference.digest"]?.removePrefix("sha256:")?.take(12)
                        if (refDigest != null) "attestation ($refDigest)" else "attestation"
                    } else {
                        desc.platform?.let { "${it.os}/${it.architecture}${it.variant?.let { v -> "/$v" }.orEmpty()}" } ?: "unknown"
                    }
                    val media = if (isAttestation) {
                        val attManifest = runCatching {
                            client.manifest(target.reference.repositoryRef.withDigest(desc.digest)).parsed as? ImageManifest
                        }.getOrNull()
                        if (attManifest != null) {
                            val kinds = attManifest.layers.map { layer ->
                                classifyAttestation(
                                    layer.annotations["in-toto.io/predicate-type"],
                                    layer.mediaType,
                                    attManifest.artifactType,
                                )
                            }.distinct()
                            val refMatchesSelected = desc.annotations["vnd.docker.reference.digest"] == null ||
                                desc.annotations["vnd.docker.reference.digest"] == resolved.manifest.digest.toString()
                            if (refMatchesSelected) {
                                collectedAttestations += fetchManifestAttestationBlobs(
                                    client,
                                    target.reference.repositoryRef,
                                    attManifest,
                                )
                            }
                            if (kinds.isNotEmpty()) "BuildKit attestation (${kinds.joinToString(", ")})" else "BuildKit attestation"
                        } else {
                            "BuildKit attestation"
                        }
                    } else {
                        desc.mediaType.orEmpty()
                    }
                    PlatformRow(plat, desc.digest.toString(), desc.size, media)
                }
                val referrers = runCatching { client.referrers(target.reference.repositoryRef, resolved.digest) }.getOrDefault(emptyList())
                for (ref in referrers) {
                    val refManifest = runCatching {
                        client.manifest(target.reference.repositoryRef.withDigest(ref.digest)).parsed as? ImageManifest
                    }.getOrNull()
                    if (refManifest != null) {
                        collectedAttestations += fetchManifestAttestationBlobs(
                            client,
                            target.reference.repositoryRef,
                            refManifest,
                        )
                    }
                }
                val annotations = (index?.annotations.orEmpty()) + manifest.annotations
                val platformSelection = if (selected != null) "selected via --platform" else "auto-selected"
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
                    attestations = collectedAttestations.distinctBy { it.digest },
                )
                if (plain) {
                    CliTables.renderInspectPlain(viewData)
                } else {
                    CliTables.renderInspect(viewData)
                }
            }

            is ImageLocation.OciArchive, is ImageLocation.DockerArchive -> {
                val path = when (target) {
                    is ImageLocation.OciArchive -> target.path
                    is ImageLocation.DockerArchive -> target.path
                }
                val tag = when (target) {
                    is ImageLocation.OciArchive -> target.tag
                    is ImageLocation.DockerArchive -> target.tag
                }
                val archive = if (path == STDIN_STDOUT_PATH) {
                    SuspendingImageArchive.open(System.`in`)
                } else {
                    SuspendingImageArchive.open(path)
                }
                archive.use { opened ->
                    val image = if (tag != null) opened.image(tag) else opened.image()
                    val meta = if (selected != null) {
                        opened.metadata(image, selected)
                    } else {
                        opened.metadata(image)
                    }
                    when {
                        raw -> println(meta.manifest.text())

                        configOnly -> println(meta.config.text())

                        jsonOutput -> {
                            val manifest = meta.imageManifest
                            val output = buildInspectOutput(
                                name = image.reference?.repositoryRef?.toString() ?: path.toString(),
                                digest = meta.manifest.digest,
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
                                digest = meta.manifest.digest.toString(),
                                selectedManifestDigest = meta.manifest.digest.toString(),
                                isIndex = false,
                                mediaType = manifest.mediaType.orEmpty(),
                                platformSelection = platformSelection,
                                manifest = manifest,
                                config = meta.config.parsed,
                                repoTags = meta.repoTags,
                                platforms = emptyList(),
                                annotations = manifest.annotations,
                            )
                            if (plain) {
                                CliTables.renderInspectPlain(viewData)
                            } else {
                                CliTables.renderInspect(viewData)
                            }
                        }
                    }
                }
            }

            else -> throw UsageError("inspect currently supports registry, oci-archive:, and docker-archive: targets")
        }
    }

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
    ): InspectViewData {
        val layers = manifest.layers.mapIndexed { idx, layer ->
            LayerRow(idx + 1, layer.digest.toString(), layer.mediaType.orEmpty(), layer.size)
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
        val media = layer.mediaType.orEmpty()
        val kind = classifyAttestation(pred, media, manifest.artifactType)
        val jsonContent = if (kind != "cache" && layer.size in 1..MAX_ATTESTATION_BYTES &&
            (media.contains("json") || media.contains("in-toto") || pred != null)
        ) {
            fetchTextBlob(client, repo, layer.digest)
        } else {
            null
        }
        AttestationBlob(kind = kind, mediaType = media, predicateType = pred, digest = layer.digest.toString(), jsonContent = jsonContent)
    }

    private suspend fun fetchTextBlob(client: SuspendingRegistryClient, repo: RepositoryRef, digest: Digest): String? = runCatching {
        val out = ByteArrayOutputStream()
        client.blob(repo, digest, out)
        val text = out.toByteArray().decodeToString().trim()
        text.takeIf { it.startsWith("{") || it.startsWith("[") }
    }.getOrNull()

    private companion object {
        private const val MAX_ATTESTATION_BYTES = 512L * 1024L
    }
}
