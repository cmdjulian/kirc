package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val CliJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
}

/**
 * Skopeo's `inspect` output: `Created` is null when the config has no creation time, `Labels` and `Env` are null when the
 * config has none, `Variant` is left out when empty.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class InspectOutput(
    @SerialName("Name") val name: String,
    @SerialName("Digest") val digest: String,
    @SerialName("RepoTags") val repoTags: List<String>,
    @SerialName("Created") val created: String?,
    @SerialName("DockerVersion") val dockerVersion: String,
    @SerialName("Labels") val labels: Map<String, String>?,
    @SerialName("Architecture") val architecture: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("Variant") val variant: String? = null,
    @SerialName("Os") val os: String,
    @SerialName("Layers") val layers: List<String>,
    @SerialName("LayersData") val layersData: List<LayerData>,
    @SerialName("Env") val env: List<String>?,
)

@Serializable
internal data class LayerData(
    @SerialName("MIMEType") val mimeType: String,
    @SerialName("Digest") val digest: String,
    @SerialName("Size") val size: Long,
    @SerialName("Annotations") val annotations: Map<String, String>? = null,
)

@Serializable
internal data class ListTagsOutput(@SerialName("Repository") val repository: String, @SerialName("Tags") val tags: List<String>)

@Serializable
internal data class CatalogOutput(@SerialName("Registry") val registry: String, @SerialName("Repositories") val repositories: List<String>)

@Serializable
internal data class ReferrerEntry(
    val digest: String,
    val mediaType: String,
    val size: Long,
    val artifactType: String? = null,
    val annotations: Map<String, String> = emptyMap(),
)

@Serializable
internal data class ReferrersOutput(val subject: String, val referrers: List<ReferrerEntry>)

@Serializable
internal data class VersionOutput(val version: String, val kircVersion: String)

@Serializable
internal data class CliErrorOutput(
    val error: String,
    val message: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val hint: String? = null,
    val exitCode: Int,
)

@Serializable
internal data class CopyOutput(
    val source: String,
    val destination: String,
    val action: String,
    val manifests: Int = 0,
    val blobs: Int = 0,
    val transferredBytes: Long = 0L,
    val dryRun: Boolean = false,
)

@Serializable
internal data class SyncTagEntry(
    val tag: String,
    val source: String,
    val destination: String,
    val manifests: Int = 0,
    val blobs: Int = 0,
    val transferredBytes: Long = 0L,
)

@Serializable
internal data class SyncOutput(val source: String, val destination: String, val dryRun: Boolean = false, val tags: List<SyncTagEntry>)

@Serializable
internal data class TagOutput(val source: String, val destination: String, val digest: String? = null, val dryRun: Boolean = false)

@Serializable
internal data class MutateOutput(
    val source: String,
    val destination: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val digest: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val platform: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val platformDigest: String? = null,
    /** The BuildKit attestation manifests `--strip-attestations` removed or rewrote. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val strippedAttestations: Int? = null,
    /** The platforms `--remove-platform` removed. */
    val removedPlatforms: List<String> = emptyList(),
    val dryRun: Boolean = false,
    /** The digest the source pointed to (a dry run resolves it like the real run). */
    val sourceDigest: String? = null,
    /** True when the changes left the image as it was: nothing was pushed (the destination got the source's digest). */
    val unchanged: Boolean = false,
)

@Serializable
internal data class IndexCreateOutput(
    val destination: String,
    val sources: List<String>,
    val digest: String? = null,
    val manifestsCount: Int,
    val dryRun: Boolean = false,
)

@Serializable
internal data class DeleteOutput(
    val target: String,
    val transport: String,
    val deleted: Boolean,
    val dryRun: Boolean = false,
    /** The manifest digest the target pointed to (registry targets). */
    val digest: String? = null,
    /** How the registry deleted it: `tag` (only the tag) or `digest` (the manifest with every tag pointing to it). */
    val method: String? = null,
    /** The tags that are gone (or would be, with a dry run): with `digest`, every tag that pointed to the manifest. */
    val deletedTags: List<String> = emptyList(),
    /** The other tags pointing to the same manifest that stay (a tag delete) or that a digest delete would take along. */
    val otherTags: List<String> = emptyList(),
)

@Serializable
internal data class LoginOutput(val registry: String, val username: String, val authenticated: Boolean = true, val method: String? = null)

@Serializable
internal data class LogoutOutput(val registry: String? = null, val all: Boolean = false, val loggedOut: Boolean = true)

internal fun buildInspectOutput(
    name: String,
    digest: Digest,
    manifest: ImageManifest,
    config: ImageConfig,
    repoTags: List<String>,
): InspectOutput = InspectOutput(
    name = name,
    digest = digest.toString(),
    repoTags = repoTags,
    created = config.created?.takeIf { it.isNotEmpty() },
    dockerVersion = "",
    labels = config.config?.labels?.takeIf { it.isNotEmpty() },
    architecture = config.architecture,
    variant = config.variant?.takeIf { it.isNotEmpty() },
    os = config.os,
    layers = manifest.layers.map { it.digest.toString() },
    layersData = manifest.layers.map { layer ->
        LayerData(
            mimeType = layer.mediaType,
            digest = layer.digest.toString(),
            size = layer.size,
            annotations = layer.annotations.takeIf { it.isNotEmpty() },
        )
    },
    env = config.config?.env?.takeIf { it.isNotEmpty() },
)
