package de.cmdjulian.kirc.cli.supplychain.sigstore

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The string member [name], or `null` if it is missing or not a string. */
internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The object member [name], or `null` if it is missing or not an object. */
internal fun JsonObject.obj(name: String): JsonObject? = this[name] as? JsonObject

/** The array member [name] as objects (other elements left out); empty if it is missing. */
internal fun JsonObject.objects(name: String): List<JsonObject> = (this[name] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

/** The integer member [name], a JSON number or (protobuf JSON's int64) a string of digits, or `null`. */
internal fun JsonObject.long(name: String): Long? = (this[name] as? JsonPrimitive)?.content?.toLongOrNull()

/**
 * [bytes] parsed as a JSON object.
 *
 * @throws SigstoreException if they are not one
 */
internal fun parseObject(bytes: ByteArray, what: String): JsonObject = parseObject(bytes.decodeToString(), what)

/**
 * [text] parsed as a JSON object.
 *
 * @throws SigstoreException if it is not one
 */
internal fun parseObject(text: String, what: String): JsonObject {
    val element: JsonElement = try {
        Json.parseToJsonElement(text)
    } catch (e: SerializationException) {
        throw SigstoreException("malformed $what: ${e.message?.lineSequence()?.firstOrNull()}", e)
    } catch (e: IllegalArgumentException) {
        throw SigstoreException("malformed $what: ${e.message?.lineSequence()?.firstOrNull()}", e)
    }
    return element as? JsonObject ?: throw SigstoreException("malformed $what: not a JSON object")
}
