package de.cmdjulian.kirc.cli.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Builds the JSON Schema of a tool's input: one property per argument, see [toolSchema]. */
internal class SchemaBuilder {
    private val properties = LinkedHashMap<String, JsonObject>()
    private val required = ArrayList<String>()

    private fun property(name: String, isRequired: Boolean, block: JsonObjectBuilder.() -> Unit) {
        properties[name] = buildJsonObject(block)
        if (isRequired) required += name
    }

    /** A string argument. */
    fun string(name: String, description: String, required: Boolean = false) = property(name, required) {
        put("type", "string")
        put("description", description)
    }

    /** A string argument that takes one of [values]. */
    fun enum(name: String, description: String, values: List<String>, default: String? = null) = property(name, false) {
        put("type", "string")
        put("description", description)
        putJsonArray("enum") { values.forEach { add(it) } }
        if (default != null) put("default", default)
    }

    /** A boolean argument, `false` unless given. */
    fun boolean(name: String, description: String) = property(name, false) {
        put("type", "boolean")
        put("description", description)
        put("default", false)
    }

    /** An integer argument of at least [minimum]. */
    fun integer(name: String, description: String, minimum: Long? = null, default: Long? = null) = property(name, false) {
        put("type", "integer")
        put("description", description)
        if (minimum != null) put("minimum", minimum)
        if (default != null) put("default", default)
    }

    /** A number argument. */
    fun number(name: String, description: String) = property(name, false) {
        put("type", "number")
        put("description", description)
    }

    /** An array of strings. */
    fun strings(name: String, description: String) = property(name, false) {
        put("type", "array")
        put("description", description)
        putJsonObject("items") { put("type", "string") }
    }

    fun build(): ToolSchema = ToolSchema(
        properties = JsonObject(properties),
        required = required.takeIf { it.isNotEmpty() },
    )
}

/** The input schema [block] describes; no `additionalProperties` restriction, so clients may send `_meta` fields. */
internal fun toolSchema(block: SchemaBuilder.() -> Unit): ToolSchema = SchemaBuilder().apply(block).build()
