package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.IMAGE_A
import de.cmdjulian.kirc.cli.IMAGE_B
import de.cmdjulian.kirc.cli.PACKAGES_A
import de.cmdjulian.kirc.cli.PACKAGES_B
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
    fun `by default diff compares size, metadata, history and layers without reading whole layers`(): Unit = client { client ->
        val result = client.callTool("diff", args { })
        withClue(result.text) { result.isError.shouldBeFalse() }
        val structured = result.structured
        structured.getValue("types").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly
            listOf("size", "metadata", "history", "layers")
        structured.containsKey("files").shouldBeFalse()
        structured.containsKey("packages").shouldBeFalse()
        structured.containsKey("identical").shouldBeFalse()
        obj(structured["size"]).containsKey("uncompressedA").shouldBeTrue()
        val metadata = obj(structured["metadata"])
        metadata.str("count") shouldBe "4"
        metadata.getValue("changes").jsonArray.size shouldBe 4
        val layers = obj(structured["layers"])
        layers.str("shared") shouldBe "1"
        layers.str("onlyA") shouldBe "1"
        obj(layers.getValue("changed").jsonArray[0]).let {
            it.str("index") shouldBe "2"
            it.str("change") shouldBe "modified"
            it.str("command") shouldBe "COPY app"
        }
        obj(obj(structured["history"]).getValue("added").jsonArray[0]).str("command") shouldBe "USER app"
        obj(structured["a"]).str("platform") shouldBe "linux/amd64"
        result.text.lines().first() shouldContain "4 metadata changes"
        result.text.lines().first() shouldContain "layers 1 shared, 1 only A, 1 only B"
        result.text.lines().first() shouldContain "history +1 -0"
        obj(structured["history"]).str("addedCount") shouldBe "1"
    }

    @Test
    fun `packages are counted first, the lists capped`(): Unit = client { client ->
        val packages = writeDiffLayout(dir.resolve("packages"), mapOf("a" to PACKAGES_A, "b" to PACKAGES_B))
        val result = client.callTool(
            "diff",
            buildJsonObject {
                put("imageA", "oci:$packages:a")
                put("imageB", "oci:$packages:b")
                put("types", "packages")
                put("limit", 1)
            },
        )
        withClue(result.text) { result.isError.shouldBeFalse() }
        val section = obj(result.structured["packages"])
        section.str("osA") shouldBe "Alpine Linux v3.20"
        section.str("upgraded") shouldBe "1"
        section.str("downgraded") shouldBe "1"
        section.str("changedCount") shouldBe "2"
        section.getValue("changed").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly
            listOf("apk busybox 1.36.1-r29 → 1.36.1-r2 ↓")
        section.getValue("added").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("npm is-odd 3.0.1")
        section.str("truncated") shouldBe "1"
        result.text shouldContain "packages 2 changed (1 up, 1 down), 1 added, 1 removed"
    }

    @Test
    fun `file=PATH types return unified diffs next to the other types`(): Unit = client { client ->
        val result = client.callTool("diff", args { put("types", "file=/usr/bin/tool") })
        withClue(result.text) { result.isError.shouldBeFalse() }
        val file = obj(result.structured.getValue("fileDiffs").jsonArray.single())
        file.str("change") shouldBe "modified"
        file.str("diff") shouldBe "@@ -1 +1 @@\n-tool-v1\n\\ No newline at end of file\n+tool-v2-longer\n\\ No newline at end of file"
        obj(file["b"]).str("layer") shouldBe "2"
        result.text shouldContain "/usr/bin/tool differs"

        val combined = client.callTool(
            "diff",
            args {
                putJsonArray("types") {
                    add("size")
                    add("file=/app/new.txt")
                }
            },
        )
        withClue(combined.text) { combined.isError.shouldBeFalse() }
        combined.text shouldContain "only in B"
        combined.text shouldContain "size "
        client.callTool("diff", args { put("types", "file=/nothing") }).isError.shouldBeTrue()
        client.callTool("diff", args { put("types", "file=") }).structured.str("error") shouldBe "usage_error"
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
        // count is what the list counts (a directory added whole is one entry): listed + truncated = count
        added.str("count") shouldBe "2"
        added.str("truncated") shouldBe "1"
        added.getValue("paths").jsonArray.size shouldBe 1
        added.str("pathCount") shouldBe "4"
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
        appFiles.containsKey("note").shouldBeFalse()

        // a path in neither image says so instead of reporting no changes
        val nowhere = client.callTool(
            "diff",
            args {
                put("types", "files")
                put("path", "/nowhere")
            },
        )
        obj(nowhere.structured["files"]).str("note") shouldBe "/nowhere exists in neither image"
        nowhere.text shouldContain "/nowhere exists in neither image"

        // depth 1: each top-level directory stands for the changes below it
        val shallow = client.callTool(
            "diff",
            args {
                put("types", "files")
                put("depth", 1)
            },
        )
        withClue(shallow.text) { shallow.isError.shouldBeFalse() }
        val shallowFiles = obj(shallow.structured["files"])
        obj(shallowFiles["added"]).str("count") shouldBe "0"
        obj(shallowFiles["added"]).str("pathCount") shouldBe "4"
        val modified = obj(shallowFiles["modified"]).getValue("paths").jsonArray.map(::obj)
        modified.map { it.str("path") } shouldContainExactly listOf("/app/", "/usr/", "/etc/")
        modified[0].str("entries") shouldBe "5"
        modified[0].getValue("changed").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("children")
        obj(shallowFiles["added"]).getValue("paths").jsonArray.size shouldBe 0
        client.callTool("diff", args { put("depth", 1) }).structured.str("error") shouldBe "usage_error"
        client.callTool(
            "diff",
            args {
                put("types", "files")
                put("depth", 0)
            },
        ).isError.shouldBeTrue()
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

        client.callTool("diff", args { put("types", "tags") }).structured.str("error") shouldBe "usage_error"
        // a limit of 0 lists every change, a negative one is refused
        client.callTool("diff", args { put("limit", 0) }).isError.shouldBeFalse()
        client.callTool("diff", args { put("limit", -1) }).isError.shouldBeTrue()
    }
}
