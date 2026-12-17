package de.cmdjulian.kirc.cli.mcp

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test

class ResultCapTest {
    private fun size(element: JsonElement) = McpOutputJson.encodeToString(JsonElement.serializer(), element).encodeToByteArray().size

    @Test
    fun `a result that fits is returned as it is`() {
        val outcome = ToolOutcome("small", buildJsonObject { put("a", 1) })
        capResult(outcome) shouldBeSameInstanceAs outcome
    }

    @Test
    fun `the largest list is cut to its first entries and the result says so`() {
        val structured = buildJsonObject {
            put("image", "app:1")
            put("hint", "use a glob")
            putJsonArray("files") { repeat(5000) { add("/usr/lib/file-number-$it.so 1234 root") } }
            putJsonArray("small") {
                add("x")
                add("y")
            }
        }
        val capped = capResult(ToolOutcome("5000 paths", structured), maxBytes = 16 * 1024)

        size(capped.structured) shouldBeLessThanOrEqual 16 * 1024
        val files = capped.structured.getValue("files").jsonArray
        files.size shouldBeLessThan 5000
        files.size shouldBeGreaterThan 100
        files.first().jsonPrimitive.content shouldBe "/usr/lib/file-number-0.so 1234 root"
        capped.structured.getValue("small").jsonArray.size shouldBe 2
        capped.structured.getValue("image").jsonPrimitive.content shouldBe "app:1"
        val note = capped.structured.getValue("resultTruncated").jsonObject
        note.getValue("maxBytes").jsonPrimitive.content shouldBe "16384"
        note.getValue("cuts").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly
            listOf("files: ${files.size} of 5000 entries kept")
        capped.structured.getValue("hint").jsonPrimitive.content shouldContain "use a glob; the result was cut"
        capped.summary shouldContain "5000 paths (result cut to fit 16384 bytes"
    }

    @Test
    fun `a long string such as a file's content is cut at its end, nested lists by their path`() {
        val structured = buildJsonObject {
            put("content", "x".repeat(40_000))
            putJsonArray("packages") {
                addJsonObject {
                    put("name", "a")
                    putJsonArray("files") { repeat(3000) { add("/opt/a/lib/library-$it.jar") } }
                }
            }
        }
        val capped = capResult(ToolOutcome("file", structured), maxBytes = 8 * 1024)

        size(capped.structured) shouldBeLessThanOrEqual 8 * 1024
        capped.structured.getValue("content").jsonPrimitive.content shouldEndWith "…"
        val cuts = capped.structured.getValue("resultTruncated").jsonObject.getValue("cuts").jsonArray.map { it.jsonPrimitive.content }
        cuts.any { it.startsWith("content: ") && it.endsWith("of 40000 characters kept") } shouldBe true
        cuts.any { it.startsWith("packages[0].files: ") } shouldBe true
        (capped.structured.getValue("packages").jsonArray[0] as JsonObject).getValue("name").jsonPrimitive.content shouldBe "a"
    }
}
