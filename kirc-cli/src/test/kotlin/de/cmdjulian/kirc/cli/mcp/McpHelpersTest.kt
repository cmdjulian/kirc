package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.LayerProgress
import de.cmdjulian.kirc.cli.service.OperationFailure
import de.cmdjulian.kirc.image.ProgressEvent
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Path

class McpHelpersTest {
    private val args = McpArguments(
        buildJsonObject {
            put("s", "text")
            put("blank", " ")
            put("n", 42)
            put("big", Long.MAX_VALUE)
            put("d", 1.5)
            put("b", true)
            put("nul", JsonNull)
            putJsonArray("list") {
                add(JsonPrimitive("a"))
                add(JsonPrimitive("b"))
            }
            putJsonArray("mixed") { add(JsonPrimitive(1)) }
            putJsonObject("o") { put("x", 1) }
        },
    )

    private inline fun invalid(block: () -> Unit): String = shouldThrow<InvalidRequestException>(block).message.orEmpty()

    @Test
    fun `arguments are read with their JSON type`() {
        args.string("s") shouldBe "text"
        args.string("absent").shouldBeNull()
        args.string("nul").shouldBeNull()
        args.requiredString("s") shouldBe "text"
        args.long("n") shouldBe 42L
        args.int("n") shouldBe 42
        args.int("absent").shouldBeNull()
        args.double("d") shouldBe 1.5
        args.double("absent").shouldBeNull()
        args.boolean("b").shouldBeTrue()
        args.boolean("absent", default = true).shouldBeTrue()
        args.strings("list") shouldContainExactly listOf("a", "b")
        args.strings("s") shouldContainExactly listOf("text")
        args.strings("absent") shouldBe emptyList()
        args.path("s") shouldBe Path.of("text")
        args.path("absent").shouldBeNull()
        args.choice("s", mapOf("text" to 1)) shouldBe 1
        args.choice("absent", mapOf("text" to 1)).shouldBeNull()
    }

    @Test
    fun `arguments of the wrong type are usage errors the model can correct`() {
        invalid { args.requiredString("blank") } shouldBe "missing required argument 'blank'"
        invalid { args.requiredString("absent") } shouldBe "missing required argument 'absent'"
        invalid { args.string("n") } shouldBe "argument 'n' must be a string"
        invalid { args.string("o") } shouldBe "argument 'o' must be a string"
        invalid { args.boolean("s") } shouldBe "argument 's' must be a boolean"
        invalid { args.boolean("n") } shouldBe "argument 'n' must be a boolean"
        invalid { args.long("s") } shouldBe "argument 's' must be an integer"
        invalid { args.long("d") } shouldBe "argument 'd' must be an integer"
        invalid { args.int("big") } shouldBe "argument 'big' is out of range"
        invalid { args.double("s") } shouldBe "argument 's' must be a number"
        invalid { args.double("b") } shouldBe "argument 'b' must be a number"
        invalid { args.strings("mixed") } shouldBe "argument 'mixed' must be an array of strings"
        invalid { args.strings("n") } shouldBe "argument 'n' must be an array of strings"
        invalid { args.strings("o") } shouldBe "argument 'o' must be an array of strings"
        invalid { args.choice("s", mapOf("a" to 1, "b" to 2)) } shouldBe "argument 's' must be one of a, b, got 'text'"
    }

    @Test
    fun `an error result carries the structured error and a readable text`() {
        val result = errorResult(OperationFailure("not_found", "no such tag", "check the tag", 1))
        result.isError shouldBe true
        val structured = result.structuredContent!!
        structured.getValue("error").jsonPrimitive.content shouldBe "not_found"
        structured.getValue("hint").jsonPrimitive.content shouldBe "check the tag"
        (result.content.single() as TextContent).text shouldBe "not_found: no such tag\nhint: check the tag"
        val withoutHint = errorResult(OperationFailure("usage_error", "bad", null, 2))
        withoutHint.structuredContent!!.containsKey("hint") shouldBe false
        (withoutHint.content.single() as TextContent).text shouldBe "usage_error: bad"
    }

    @Test
    fun `progress messages are sent in order before sending returns`(): Unit = runBlocking {
        val sent = mutableListOf<ProgressNotification>()
        val progress = McpProgress(RequestId("token"))
        val result = progress.sending({ sent += it }) {
            progress.message("first")
            progress.message("second")
            "done"
        }
        result shouldBe "done"
        sent.map { it.params.message } shouldContainExactly listOf("first", "second")
        sent.map { it.params.progress } shouldContainExactly listOf(1.0, 2.0)
        sent.forEach { it.params.total.shouldBeNull() }
    }

    @Test
    fun `a blob read from the blob cache is reported as cached, a downloaded one as done`(): Unit = runBlocking {
        val sent = mutableListOf<String?>()
        val progress = McpProgress(RequestId("token"))
        progress.sending({ sent += it.params.message }) {
            progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, "aaaaaaaaaaaa", 1024, 1024, totalBlobs = 2, cached = true))
            progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, "bbbbbbbbbbbb", 2048, 2048, totalBlobs = 2))
            progress.layer(LayerProgress(ProgressEvent.Kind.PROGRESS, "bbbbbbbbbbbb", 10, 2048))
        }
        sent shouldContainExactly listOf("aaaaaaaaaaaa: cached (1.0 KiB) (1/2)", "bbbbbbbbbbbb: done (2.0 KiB) (2/2)")
    }

    @Test
    fun `progress from many threads at once reaches the client in order`(): Unit = runBlocking {
        val sent = mutableListOf<Double>()
        val progress = McpProgress(RequestId("token"))
        progress.sending({ sent += it.params.progress }) {
            val threads = List(8) { n -> Thread.ofPlatform().start { repeat(200) { progress.message("t$n-$it") } } }
            threads.forEach(Thread::join)
        }
        sent.size shouldBe 1600
        sent.zipWithNext().all { (a, b) -> b > a }.shouldBeTrue()
    }

    @Test
    fun `a step is sent at once, its advance at most once per interval and always when it completes`(): Unit = runBlocking {
        var now = 0L
        val sent = mutableListOf<String>()
        val progress = McpProgress(RequestId("token"), advanceInterval = 1_000, clock = { now })
        progress.sending({ sent += it.params.message.orEmpty() }) {
            progress.step("Querying OSV for 3 packages")
            now = 1_500
            progress.advance(1, 3)
            now = 1_600
            progress.advance(2, 3) // within the interval: dropped
            progress.advance(3, 3) // complete: always sent
            progress.transfer("Detecting packages in", "alpine:3", null)
            progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, "abc", 10, 2048, totalBlobs = 2))
            progress.layer(LayerProgress(ProgressEvent.Kind.EXISTED, "def", 0, 0))
            progress.layer(LayerProgress(ProgressEvent.Kind.PROGRESS, "def", 0, 0))
            progress.message("Copied")
            progress.layer(LayerProgress(ProgressEvent.Kind.MOUNTED, "ghi", 0, 0))
        }
        sent shouldContainExactly listOf(
            "Querying OSV for 3 packages",
            "Querying OSV for 3 packages (1/3)",
            "Querying OSV for 3 packages (3/3)",
            "Detecting packages in the layers of alpine:3",
            "abc: done (2.0 KiB) (1/2)",
            "def: exists (2/2)",
            "Copied",
            "ghi: mounted",
        )
    }

    @Test
    fun `errors are phrased for the model, naming tools and arguments instead of commands and options`() {
        mcpPhrasing("inspect it with kirc artifact show x --tag-regex '^v' or kirc analyze files y") shouldBe
            "inspect it with artifact_show x tagRegex '^v' or analyze_files y"
        mcpPhrasing("pass --all-tags (MCP: allTags) to delete them") shouldBe "pass allTags to delete them"
        mcpPhrasing("log in (kirc login docker.io)") shouldBe "log in (kirc login docker.io)"
        mcpPhrasing("use kirc ls repo") shouldBe "use list repo"
        val result = errorResult(OperationFailure("usage_error", "see kirc inspect", "add --max-results 5", 2))
        result.structuredContent!!.getValue("message").jsonPrimitive.content shouldBe "see inspect"
        result.structuredContent!!.getValue("hint").jsonPrimitive.content shouldBe "add maxResults 5"
    }

    @Test
    fun `the schema lists the properties, their types and what is required`() {
        val schema = toolSchema {
            string("image", "The image", required = true)
            enum("mode", "The mode", listOf("a", "b"), default = "a")
            boolean("dryRun", "Only plan")
            integer("limit", "At most", minimum = 1, default = 20)
            number("ratio", "A ratio")
            strings("platforms", "Platforms")
        }
        schema.required shouldContainExactly listOf("image")
        val properties = schema.properties!!
        properties.getValue("mode").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly
            listOf("a", "b")
        properties.getValue("limit").jsonObject.getValue("minimum").jsonPrimitive.content shouldBe "1"
        properties.getValue("ratio").jsonObject.getValue("type").jsonPrimitive.content shouldBe "number"
        properties.getValue("platforms").jsonObject.getValue("items").toString() shouldContain "string"
        toolSchema { boolean("x", "x") }.required.shouldBeNull()
    }
}
