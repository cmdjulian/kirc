package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidManifestException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The JSON configuration of the model: unknown keys are ignored, `null` and defaults are not written, and `null`
 * values in the input fall back to the property default (Docker writes `"Labels": null` and the like).
 */
internal val ModelJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = false
    coerceInputValues = true
}

/**
 * Decodes [bytes] like Go's `encoding/json` would: keys are matched exactly first, then case-insensitively
 * (Windows images write `"rootfS"` and `"cmd"`), unknown keys are ignored.
 *
 * @throws InvalidManifestException if [bytes] is not valid JSON or misses required fields
 */
internal fun <T> decodeModel(deserializer: DeserializationStrategy<T>, bytes: ByteArray, what: String): T =
    decodeModel(deserializer, parseJson(bytes, what), what)

internal fun <T> decodeModel(deserializer: DeserializationStrategy<T>, element: JsonElement, what: String): T = try {
    ModelJson.decodeFromJsonElement(deserializer, foldKeys(element, deserializer.descriptor))
} catch (e: SerializationException) {
    throw InvalidManifestException("invalid $what: ${e.message}", e)
} catch (e: IllegalArgumentException) {
    throw InvalidManifestException("invalid $what: ${e.message}", e)
}

internal fun parseJson(bytes: ByteArray, what: String): JsonElement = try {
    ModelJson.parseToJsonElement(bytes.decodeToString())
} catch (e: SerializationException) {
    throw InvalidManifestException("invalid $what: ${e.message}", e)
}

/** Renames object keys that match a property of [descriptor] only case-insensitively to the property name. */
private fun foldKeys(element: JsonElement, descriptor: SerialDescriptor): JsonElement = when {
    element is JsonObject && descriptor.kind == StructureKind.CLASS -> {
        val folded = LinkedHashMap<String, JsonElement>(element.size)
        for ([key, value] in element) {
            var index = descriptor.getElementIndex(key)
            var name = key
            if (index < 0) {
                index = (0 until descriptor.elementsCount).firstOrNull {
                    descriptor.getElementName(it).equals(key, ignoreCase = true)
                } ?: -1
                if (index >= 0 && descriptor.getElementName(index) !in element) name = descriptor.getElementName(index)
            }
            folded[name] = if (index >= 0) foldKeys(value, descriptor.getElementDescriptor(index)) else value
        }
        JsonObject(folded)
    }

    element is JsonObject && descriptor.kind == StructureKind.MAP ->
        JsonObject(element.mapValues { foldKeys(it.value, descriptor.getElementDescriptor(1)) })

    element is JsonArray && descriptor.kind == StructureKind.LIST ->
        JsonArray(element.map { foldKeys(it, descriptor.getElementDescriptor(0)) })

    else -> element
}
