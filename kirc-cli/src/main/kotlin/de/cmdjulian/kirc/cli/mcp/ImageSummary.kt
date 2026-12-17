package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.DEFAULT_USER
import de.cmdjulian.kirc.cli.InspectViewData
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** JSON for tool results: compact, and fields at their defaults (empty lists, nulls) left out to save tokens. */
internal val McpOutputJson: Json = Json {
    encodeDefaults = false
    explicitNulls = false
}

/**
 * What a model needs to know about an image, answered from the manifest and the config alone: platform, sizes, layers,
 * how it runs (user, entrypoint, ports, env), labels, which attestations exist, and on request the build history and
 * the repository's tags.
 */
@Serializable
internal data class ImageSummary(
    val reference: String,
    val digest: String,
    /** The digest of the platform's manifest, when [digest] is that of a multi-platform index. */
    val manifestDigest: String? = null,
    val platform: String,
    /** The platforms of a multi-platform image. */
    val platforms: List<String> = emptyList(),
    val created: String? = null,
    val author: String? = null,
    /** What pulling this platform transfers: the config and all layers, compressed. */
    val compressedSizeBytes: Long,
    /** With uncompressedSize: the estimated size of all layers unpacked, when every layer's size could be told. */
    val uncompressedSizeBytes: Long? = null,
    val layers: List<LayerSummary> = emptyList(),
    /** The user the container runs as; `root` when the image sets none. */
    val user: String,
    val entrypoint: List<String> = emptyList(),
    val cmd: List<String> = emptyList(),
    val workingDir: String? = null,
    val exposedPorts: List<String> = emptyList(),
    val env: List<String> = emptyList(),
    val volumes: List<String> = emptyList(),
    val stopSignal: String? = null,
    val healthcheck: List<String> = emptyList(),
    val labels: Map<String, String> = emptyMap(),
    /** The base image named by the OCI annotations, if the build recorded it. */
    val baseImage: String? = null,
    /** The kinds of attestations attached (sbom, provenance, signature, ...); read them with the artifact_* tools. */
    val attestations: List<String> = emptyList(),
    val historySteps: Int = 0,
    val history: List<HistoryStep>? = null,
    val tagCount: Int? = null,
    val tags: List<String>? = null,
    /** The sha256-* signature, attestation and referrer tags left out of [tags] and [tagCount]. */
    val hiddenTagCount: Int? = null,
)

/** A layer: its position (1 = base), digest, compressed and (with uncompressedSize, estimated) uncompressed size. */
@Serializable
internal data class LayerSummary(
    val index: Int,
    val digest: String,
    val compressedSizeBytes: Long,
    val uncompressedSizeBytes: Long? = null,
)

/** A build step: the layer it created (none for metadata-only steps), when and the shortened command. */
@Serializable
internal data class HistoryStep(val layer: Int? = null, val created: String? = null, val command: String)

private const val MAX_TAGS = 30
private const val MAX_COMMAND_LENGTH = 200
private const val BASE_NAME = "org.opencontainers.image.base.name"
private const val BASE_DIGEST = "org.opencontainers.image.base.digest"

/** The summary of [view]; [withHistory] adds the build steps, [withTags] up to 30 of the newest tags. */
internal fun imageSummary(view: InspectViewData, withHistory: Boolean, withTags: Boolean): ImageSummary {
    val platform = listOfNotNull(view.os, view.architecture, view.variant).joinToString("/")
    val baseName = view.annotations[BASE_NAME]
    val baseDigest = view.annotations[BASE_DIGEST]
    val attestationKinds = view.platforms.flatMap { it.attestationKinds } + view.attestations.map { it.kind }
    var layer = 0
    val history = view.history.map { step ->
        HistoryStep(
            layer = if (step.emptyLayer) null else ++layer,
            created = step.created.ifEmpty { null },
            command = shortenCommand(step.command),
        )
    }
    return ImageSummary(
        reference = view.reference,
        digest = view.digest,
        manifestDigest = view.selectedManifestDigest.takeIf { it != view.digest },
        platform = platform,
        platforms = view.platforms.filter { it.attestationKinds.isEmpty() && !it.platform.startsWith("attestation") }.map { it.platform },
        created = view.created.ifEmpty { null },
        author = view.author,
        compressedSizeBytes = view.totalSizeBytes,
        uncompressedSizeBytes = view.uncompressedSizeBytes,
        layers = view.layers.map { LayerSummary(it.index, it.digest.take(SHORT_DIGEST_LENGTH), it.sizeBytes, it.uncompressedSizeBytes) },
        user = view.user?.ifEmpty { null } ?: DEFAULT_USER,
        entrypoint = view.entrypoint,
        cmd = view.cmd,
        workingDir = view.workingDir?.ifEmpty { null },
        exposedPorts = view.exposedPorts,
        env = view.env,
        volumes = view.volumes,
        stopSignal = view.stopSignal,
        healthcheck = view.healthcheck,
        labels = view.labels,
        baseImage = baseName?.let { name -> baseDigest?.let { "$name@$it" } ?: name },
        attestations = attestationKinds.distinct(),
        historySteps = view.history.size,
        history = history.takeIf { withHistory },
        tagCount = view.repoTags.size.takeIf { withTags },
        tags = view.repoTags.take(MAX_TAGS).takeIf { withTags },
        hiddenTagCount = view.hiddenTagCount.takeIf { withTags && it > 0 },
    )
}

/** `sha256:` and 12 hex digits: enough to name a layer (the file tools accept a digest prefix). */
internal const val SHORT_DIGEST_LENGTH = 19

/** [command] without the shell wrapper and `#(nop)` marker builders add, whitespace collapsed, at most 200 characters. */
internal fun shortenCommand(command: String): String {
    val plain = command.removePrefix("/bin/sh -c ").removePrefix("#(nop) ").replace(Regex("\\s+"), " ").trim()
    return if (plain.length <= MAX_COMMAND_LENGTH) plain else plain.take(MAX_COMMAND_LENGTH - 1) + "…"
}

/** [value] as a JSON object with [McpOutputJson]. */
internal fun ImageSummary.toJson(): JsonObject = McpOutputJson.encodeToJsonElement(ImageSummary.serializer(), this).jsonObject
