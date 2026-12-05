package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val CliJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
}

@Serializable
internal data class InspectOutput(
    @SerialName("Name") val name: String,
    @SerialName("Digest") val digest: String,
    @SerialName("RepoTags") val repoTags: List<String>,
    @SerialName("Created") val created: String,
    @SerialName("DockerVersion") val dockerVersion: String,
    @SerialName("Labels") val labels: Map<String, String>,
    @SerialName("Architecture") val architecture: String,
    @SerialName("Os") val os: String,
    @SerialName("Layers") val layers: List<String>,
    @SerialName("LayersData") val layersData: List<LayerData>,
    @SerialName("Env") val env: List<String>,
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
    created = config.created.orEmpty(),
    dockerVersion = "",
    labels = config.config?.labels.orEmpty(),
    architecture = config.architecture,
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
    env = config.config?.env.orEmpty(),
)
