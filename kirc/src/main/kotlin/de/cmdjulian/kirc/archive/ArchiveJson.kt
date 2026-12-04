package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** One image of the `manifest.json` that `docker save` writes. Paths are relative to the archive root. */
@Serializable
internal class ManifestJsonEntry(
    @SerialName("Config") val config: String,
    @SerialName("RepoTags") val repoTags: List<String>? = null,
    @SerialName("Layers") val layers: List<String> = emptyList(),
    /** Descriptors by diff id; Docker writes them for foreign layers and (since 25) for every layer. */
    @SerialName("LayerSources") val layerSources: Map<Digest, Descriptor>? = null,
)

/** Reads and writes `manifest.json` and `repositories` like Docker: unknown keys ignored, nothing `null` written. */
internal object ArchiveJson {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    private val manifestSerializer = ListSerializer(ManifestJsonEntry.serializer())
    private val repositoriesSerializer = MapSerializer(String.serializer(), MapSerializer(String.serializer(), String.serializer()))

    fun manifest(bytes: ByteArray, file: Any): List<ManifestJsonEntry> =
        decode("manifest.json", file) { json.decodeFromString(manifestSerializer, bytes.decodeToString()) }

    fun repositories(bytes: ByteArray, file: Any): Map<String, Map<String, String>> =
        decode("repositories", file) { json.decodeFromString(repositoriesSerializer, bytes.decodeToString()) }

    fun encodeManifest(entries: List<ManifestJsonEntry>): ByteArray = json.encodeToString(manifestSerializer, entries).encodeToByteArray()

    fun encodeRepositories(repositories: Map<String, Map<String, String>>): ByteArray =
        json.encodeToString(repositoriesSerializer, repositories).encodeToByteArray()

    private inline fun <T> decode(what: String, file: Any, block: () -> T): T = try {
        block()
    } catch (e: SerializationException) {
        corrupt("invalid $what in $file: ${e.message}", e)
    } catch (e: IllegalArgumentException) {
        corrupt("invalid $what in $file: ${e.message}", e)
    }
}
