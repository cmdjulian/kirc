package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One image of the `manifest.json` that `docker save` writes. Paths are relative to the archive root. */
@Serializable
internal class ManifestJsonEntry(
    @SerialName("Config") val config: String,
    @SerialName("RepoTags") val repoTags: List<String>? = null,
    @SerialName("Layers") val layers: List<String> = emptyList(),
    /** Descriptors by diff id; Docker writes them for foreign layers and (since 25) for every layer. */
    @SerialName("LayerSources") val layerSources: Map<Digest, Descriptor>? = null,
)
