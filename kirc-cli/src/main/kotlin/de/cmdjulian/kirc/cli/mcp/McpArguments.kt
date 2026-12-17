package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.StdioPolicy
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.Path

/**
 * The arguments of a tool call. Every accessor refuses a value of the wrong type with an [InvalidRequestException], so
 * a bad call becomes a `usage_error` tool result the model can correct, not a protocol error.
 */
internal class McpArguments(private val json: JsonObject) {
    private fun value(name: String): JsonElement? = json[name]?.takeUnless { it is JsonNull }

    private fun primitive(name: String, type: String): JsonPrimitive? {
        val element = value(name) ?: return null
        return element as? JsonPrimitive ?: throw InvalidRequestException("argument '$name' must be $type")
    }

    /** The string [name], `null` if absent. */
    fun string(name: String): String? {
        val primitive = primitive(name, "a string") ?: return null
        if (!primitive.isString) throw InvalidRequestException("argument '$name' must be a string")
        return primitive.content
    }

    /** The required non-empty string [name]. */
    fun requiredString(name: String): String =
        string(name)?.takeIf { it.isNotBlank() } ?: throw InvalidRequestException("missing required argument '$name'")

    /** The boolean [name], [default] if absent. */
    fun boolean(name: String, default: Boolean = false): Boolean {
        val primitive = primitive(name, "a boolean") ?: return default
        if (primitive.isString) throw InvalidRequestException("argument '$name' must be a boolean")
        return primitive.booleanOrNull ?: throw InvalidRequestException("argument '$name' must be a boolean")
    }

    /** The integer [name], `null` if absent. */
    fun long(name: String): Long? {
        val primitive = primitive(name, "an integer") ?: return null
        if (primitive.isString) throw InvalidRequestException("argument '$name' must be an integer")
        return primitive.longOrNull ?: throw InvalidRequestException("argument '$name' must be an integer")
    }

    /** The integer [name] as an [Int], `null` if absent. */
    fun int(name: String): Int? = long(name)?.let {
        if (it !in Int.MIN_VALUE..Int.MAX_VALUE) throw InvalidRequestException("argument '$name' is out of range")
        it.toInt()
    }

    /** The number [name], `null` if absent. */
    fun double(name: String): Double? {
        val primitive = primitive(name, "a number") ?: return null
        if (primitive.isString) throw InvalidRequestException("argument '$name' must be a number")
        return primitive.doubleOrNull ?: throw InvalidRequestException("argument '$name' must be a number")
    }

    /** The string array [name], empty if absent; a single string is taken as a one-element array. */
    fun strings(name: String): List<String> = when (val element = value(name)) {
        null -> emptyList()

        is JsonArray -> element.map { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw InvalidRequestException("argument '$name' must be an array of strings")
        }

        is JsonPrimitive -> if (element.isString) {
            listOf(element.content)
        } else {
            throw InvalidRequestException("argument '$name' must be an array of strings")
        }

        else -> throw InvalidRequestException("argument '$name' must be an array of strings")
    }

    /** The path [name], `null` if absent. */
    fun path(name: String): Path? = string(name)?.let(Path::of)

    /** The path [name] of a file the server reads, `null` if absent; never stdin, which carries the protocol. */
    fun readablePath(name: String): Path? = path(name)?.also(StdioPolicy::checkReadable)

    /** The value of [name] that must be one of [allowed] (by id, ignoring case), `null` if absent. */
    fun <T> choice(name: String, allowed: Map<String, T>): T? {
        val raw = string(name) ?: return null
        return allowed[raw]
            ?: allowed.entries.firstOrNull { it.key.equals(raw, ignoreCase = true) }?.value
            ?: throw InvalidRequestException("argument '$name' must be one of ${allowed.keys.joinToString()}, got '$raw'")
    }
}
