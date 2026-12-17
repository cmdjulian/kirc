package de.cmdjulian.kirc.cli.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The most bytes of JSON a tool result carries (the structured content; the text content repeats it after the
 * summary). The tools cap their own lists, but a limit of 0, a long file or a big SBOM can still grow past what a
 * model's context holds; [capResult] cuts what is left.
 */
internal const val MAX_MCP_RESULT_BYTES = 64 * 1024

/** A string shorter than this is never cut: it is a name, a digest or a message, not bulk content. */
private const val MIN_CUT_STRING = 512

/** How often [capResult] cuts before it gives up (each cut takes away at least the excess of its node). */
private const val MAX_CUTS = 64

/** Part of a cut node kept below its share, so the next round rarely has to cut it again. */
private const val CUT_MARGIN = 0.9

/**
 * [outcome] as it is when its structured result fits [maxBytes] of JSON, else with its largest arrays and strings cut
 * until it does: an array keeps its first elements, a string its beginning. The result then says what was cut in
 * `resultTruncated` (`maxBytes`, `cuts`: `files: 120 of 4000 kept`) and a `hint`, and the summary says it too.
 */
internal fun capResult(outcome: ToolOutcome, maxBytes: Int = MAX_MCP_RESULT_BYTES): ToolOutcome {
    var structured: JsonObject = outcome.structured
    if (byteSize(structured) <= maxBytes) return outcome
    // room for the note about the cuts
    val budget = (maxBytes - NOTE_RESERVE).coerceAtLeast(maxBytes / 2)
    val cuts = LinkedHashMap<String, Cut>()
    var rounds = 0
    while (rounds++ < MAX_CUTS) {
        val size = byteSize(structured)
        if (size <= budget) break
        val target = largestCuttable(structured, "") ?: break
        val excess = size - budget
        val keepShare = ((target.size - excess).toDouble() / target.size * CUT_MARGIN).coerceAtLeast(0.0)
        structured = replaceAt(structured, target.path, 0) { node -> cut(node, keepShare, target.label, cuts) } as JsonObject
    }
    val noted = buildJsonObject {
        for ((key, value) in structured) if (key != "hint" && key != "resultTruncated") put(key, value)
        put(
            "resultTruncated",
            buildJsonObject {
                put("maxBytes", maxBytes)
                putJsonArray("cuts") { cuts.values.forEach { add(it.describe()) } }
            },
        )
        val hint = "the result was cut to $maxBytes bytes: narrow the request (a lower limit, a path, a name filter)"
        put("hint", (structured["hint"] as? JsonPrimitive)?.content?.let { "$it; $hint" } ?: hint)
    }
    return ToolOutcome("${outcome.summary} (result cut to fit $maxBytes bytes, see resultTruncated)", noted)
}

private const val NOTE_RESERVE = 1024

/** What one cut took away: [kept] of [total] elements (or characters, for a string). */
private class Cut(val label: String, val total: Int, var kept: Int, val unit: String) {
    fun describe(): String = "$label: $kept of $total $unit kept"
}

/** A node that can be cut: an array of two or more elements, or a long string, at [path] (keys and indices). */
private class Target(val path: List<Any>, val label: String, val size: Int)

private fun byteSize(element: JsonElement): Int = McpOutputJson.encodeToString(JsonElement.serializer(), element).encodeToByteArray().size

/** The largest cuttable node below [element] by its encoded size, the deepest one when a parent is not larger. */
private fun largestCuttable(element: JsonElement, label: String): Target? {
    var best: Target? = null
    fun consider(candidate: Target?) {
        if (candidate != null && candidate.size > (best?.size ?: 0)) best = candidate
    }
    when (element) {
        is JsonObject -> for ((key, value) in element) {
            val childLabel = if (label.isEmpty()) key else "$label.$key"
            consider(largestCuttable(value, childLabel)?.let { Target(listOf<Any>(key) + it.path, it.label, it.size) })
        }

        is JsonArray -> {
            if (element.size >= 2) consider(Target(emptyList(), label, byteSize(element)))
            element.forEachIndexed { index, value ->
                consider(largestCuttable(value, "$label[$index]")?.let { Target(listOf<Any>(index) + it.path, it.label, it.size) })
            }
        }

        is JsonPrimitive -> if (element.isString && element.content.length >= MIN_CUT_STRING) {
            consider(Target(emptyList(), label, byteSize(element)))
        }
    }
    return best
}

private fun replaceAt(element: JsonElement, path: List<Any>, depth: Int, change: (JsonElement) -> JsonElement): JsonElement {
    if (depth == path.size) return change(element)
    return when (val step = path[depth]) {
        is String -> JsonObject(
            (element as JsonObject).mapValues { (key, value) -> if (key == step) replaceAt(value, path, depth + 1, change) else value },
        )

        else -> JsonArray(
            (element as JsonArray).mapIndexed { index, value -> if (index == step) replaceAt(value, path, depth + 1, change) else value },
        )
    }
}

private fun cut(node: JsonElement, keepShare: Double, label: String, cuts: MutableMap<String, Cut>): JsonElement = when (node) {
    is JsonArray -> {
        val keep = (node.size * keepShare).toInt().coerceIn(1, node.size - 1)
        val record = cuts.getOrPut(label) { Cut(label, node.size, node.size, "entries") }
        record.kept = keep
        JsonArray(node.take(keep))
    }

    else -> {
        val text = (node as JsonPrimitive).content
        val keep = (text.length * keepShare).toInt().coerceIn(0, text.length - 1)
        val record = cuts.getOrPut(label) { Cut(label, text.length, text.length, "characters") }
        record.kept = keep
        JsonPrimitive(text.take(keep) + "…")
    }
}
