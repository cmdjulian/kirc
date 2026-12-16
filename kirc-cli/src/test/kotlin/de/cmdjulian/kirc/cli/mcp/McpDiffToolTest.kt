package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.IMAGE_A
import de.cmdjulian.kirc.cli.IMAGE_B
import de.cmdjulian.kirc.cli.writeDiffLayout
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@Timeout(120)
class McpDiffToolTest {
    @TempDir
    lateinit var dir: Path

    private val layout: Path by lazy { writeDiffLayout(dir.resolve("layout"), mapOf("a" to IMAGE_A, "b" to IMAGE_B)) }

    private fun args(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("imageA", "oci:$layout:a")
        put("imageB", "oci:$layout:b")
        block()
    }

    private fun <T> client(block: (McpTestClient) -> T): T = McpTestClient().use { client ->
        client.start(kircMcpServer(readOnly = true))
        client.initialize()
        block(client)
    }

    @Test
    fun `by default diff compares metadata, layers and history without the files`(): Unit = client { client ->
        val result = client.callTool("diff", args { })
        withClue(result.text) { result.isError.shouldBeFalse() }
        val structured = result.structured
        structured.getValue("types").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("metadata", "layers", "history")
        structured.containsKey("files").shouldBeFalse()
        structured.containsKey("identical").shouldBeFalse()
        structured.getValue("metadata").jsonArray.size shouldBe 4
        val layers = obj(structured["layers"])
        layers.str("shared") shouldBe "1"
        obj(layers.getValue("onlyA").jsonArray[0]).str("command") shouldBe "COPY app"
        obj(obj(structured["history"]).getValue("added").jsonArray[0]).str("command") shouldBe "USER app"
        obj(structured["a"]).str("platform") shouldBe "linux/amd64"
        result.text.lines().first() shouldContain "4 metadata changes, layers 1 shared, 1 only A, 1 only B"
        result.text.lines().first() shouldContain "history +1 -0"
    }

    @Test
    fun `files lists the changed paths capped by limit, largest change first, narrowed by path`(): Unit = client { client ->
        val all = client.callTool(
            "diff",
            args {
                putJsonArray("types") { add("files") }
                put("limit", 1)
            },
            progressToken = "diff",
        )
        withClue(all.text) { all.isError.shouldBeFalse() }
        val files = obj(all.structured["files"])
        val added = obj(files["added"])
        added.str("count") shouldBe "4"
        added.str("truncated") shouldBe "1"
        obj(added.getValue("paths").jsonArray[0]).str("path") shouldBe "/app/new.txt"
        val removed = obj(files["removed"])
        obj(removed.getValue("paths").jsonArray[0]).let {
            it.str("path") shouldBe "/usr/share/doc/"
            it.str("entries") shouldBe "3"
        }
        obj(obj(files["modified"]).getValue("paths").jsonArray[0]).let {
            it.str("path") shouldBe "/usr/bin/tool"
            it.str("sizeB") shouldBe "14"
        }
        files.str("mtimeOnly") shouldBe "1"
        all.structured.containsKey("metadata").shouldBeFalse()
        all.text shouldContain "files +4 -4 ~3"

        val app = client.callTool(
            "diff",
            args {
                put("types", "files")
                put("path", "/app")
            },
        )
        val appFiles = obj(app.structured["files"])
        appFiles.str("path") shouldBe "/app"
        appFiles.containsKey("modified").shouldBeFalse()
        obj(appFiles["removed"]).str("count") shouldBe "1"
    }

    @Test
    fun `identical images, a path without files and an unknown type`(): Unit = client { client ->
        val identical = client.callTool(
            "diff",
            buildJsonObject {
                put("imageA", "oci:$layout:a")
                put("imageB", "oci:$layout:a")
                put("types", "all")
            },
        )
        identical.structured.str("identical") shouldBe "true"
        identical.text shouldContain "identical"

        val pathOnly = client.callTool("diff", args { put("path", "/app") })
        pathOnly.isError.shouldBeTrue()
        pathOnly.structured.str("error") shouldBe "usage_error"

        client.callTool("diff", args { put("types", "packages") }).structured.str("error") shouldBe "usage_error"
        client.callTool("diff", args { put("limit", 0) }).isError.shouldBeTrue()
    }
}
