package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.EndlessFifo
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.toolsEpilog
import de.cmdjulian.kirc.cli.writeTestLayout
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@Timeout(120)
class McpServerTest {
    private fun client(readOnly: Boolean = false): McpTestClient = McpTestClient().also {
        it.start(kircMcpServer(readOnly))
        it.initialize()
    }

    private fun args(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(block)

    private fun McpTestClient.toolsByName(): Map<String, JsonObject> =
        request("tools/list").getValue("result").jsonObject.getValue("tools").jsonArray.associate {
            it.jsonObject.str("name") to it.jsonObject
        }

    @Test
    fun `initialize names the server after the CLI and lists one tool per operation with annotations`() {
        McpTestClient().use { client ->
            client.start(kircMcpServer(readOnly = false))
            val init = client.initialize().getValue("result").jsonObject
            init.getValue("serverInfo").jsonObject.str("name") shouldBe "kirc"
            init.str("instructions") shouldContain "Docker config"
            init.str("instructions") shouldContain
                "Write tools (copy, sync, tag, delete, mutate, index_create, artifact_push, artifact_rm) accept dryRun"

            val tools = client.toolsByName()
            tools.keys shouldContainExactlyInAnyOrder READ_ONLY_TOOLS + WRITE_TOOLS
            for (name in READ_ONLY_TOOLS) {
                withClue(name) { obj(tools.getValue(name)["annotations"]).str("readOnlyHint") shouldBe "true" }
            }
            for (name in WRITE_TOOLS) {
                val annotations = obj(tools.getValue(name)["annotations"])
                withClue(name) {
                    annotations.str("readOnlyHint") shouldBe "false"
                    annotations.str("destructiveHint") shouldBe "true"
                }
            }
            obj(tools.getValue("mutate")["annotations"]).str("idempotentHint") shouldBe "false"
            val copySchema = obj(tools.getValue("copy")["inputSchema"])
            copySchema.getValue("required").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("source", "destination")
            obj(copySchema["properties"]).containsKey("platforms").shouldBeTrue()
        }
    }

    @Test
    fun `--read-only lists only the tools that change nothing`() {
        McpTestClient().use { client ->
            client.start(kircMcpServer(readOnly = true))
            val instructions = client.initialize().getValue("result").jsonObject.str("instructions")
            client.toolsByName().keys shouldContainExactlyInAnyOrder READ_ONLY_TOOLS
            // SDK 0.17+ answers a call to a tool the server does not have with a protocol error, not an error result
            val rejected = client.callToolResponse("delete", args { put("target", "localhost:1/app:1") })
            withClue(rejected.toString()) { rejected.containsKey("result").shouldBeFalse() }
            obj(rejected["error"]).str("code") shouldBe "-32602"
            // the instructions name no tool this server does not have
            instructions shouldContain "read-only"
            instructions shouldNotContain "Write tools"
            instructions shouldNotContain "dryRun"
        }
    }

    @Test
    fun `kirc mcp --help lists the tools from the registry, read-only first`() {
        val help = toolsEpilog(KircTools().tools(readOnly = false))
        help shouldContain "${READ_ONLY_TOOLS.size} read-only"
        help shouldContain "${WRITE_TOOLS.size} that write"
        for (name in READ_ONLY_TOOLS + WRITE_TOOLS) help shouldContain "`$name`"
        help.substringAfter("that write") shouldContain "`artifact_rm`"
        help.substringBefore("that write") shouldNotContain "`copy`"
    }

    @Test
    fun `version returns the receipt of version --json as structured content`() {
        client().use { client ->
            val result = client.callTool("version")
            result.isError.shouldBeFalse()
            result.structured.keys shouldContainExactlyInAnyOrder listOf("version", "kircVersion")
            result.text shouldStartWith "kirc "

            val unknown = client.callTool("version", args { put("bogus", 1) })
            unknown.isError.shouldBeTrue()
            unknown.structured.str("error") shouldBe "usage_error"
            unknown.structured.str("message") shouldBe "unknown argument 'bogus' for version; it takes none"
            val misspelled = client.callTool(
                "list",
                args {
                    put("target", "localhost:1/a")
                    put("tagregex", "x")
                },
            )
            misspelled.structured.str("message") shouldContain "unknown argument 'tagregex' for list; it takes "
            misspelled.structured.str("message") shouldContain "tagRegex"
        }
    }

    @Test
    fun `inspect, tag and copy work against a registry`(@TempDir dir: Path) {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            client().use { client ->
                val image = "${registry.authority}/app:1"
                val summary = client.callTool("inspect", args { put("image", image) })
                withClue(summary.text) { summary.isError.shouldBeFalse() }
                summary.structured.str("platform") shouldBe "linux/amd64"
                summary.structured.str("digest") shouldStartWith "sha256:"
                summary.structured.str("user") shouldBe "root (default)"
                summary.structured.containsKey("tags") shouldBe false
                summary.text.lines().size shouldBe 2

                val digest = client.callTool(
                    "inspect",
                    args {
                        put("image", image)
                        put("mode", "digest")
                    },
                )
                digest.structured.str("digest") shouldBe summary.structured.str("digest")

                val raw = client.callTool(
                    "inspect",
                    args {
                        put("image", image)
                        put("mode", "raw")
                    },
                )
                obj(raw.structured["json"]).str("mediaType") shouldBe "application/vnd.oci.image.manifest.v1+json"

                val config = client.callTool(
                    "inspect",
                    args {
                        put("image", image)
                        put("mode", "config")
                    },
                )
                obj(config.structured["json"]).str("os") shouldBe "linux"

                val dryTag = client.callTool(
                    "tag",
                    args {
                        put("image", image)
                        put("newTag", "2")
                        put("dryRun", true)
                    },
                )
                dryTag.structured.str("dryRun") shouldBe "true"
                registry.manifest("app", "2").shouldBeNull()

                val tagged = client.callTool(
                    "tag",
                    args {
                        put("image", image)
                        put("newTag", "2")
                    },
                )
                tagged.structured.str("digest") shouldBe summary.structured.str("digest")
                registry.manifest("app", "2").shouldNotBeNull()

                val layout = dir.resolve("layout")
                val copied = client.callTool(
                    "copy",
                    args {
                        put("source", image)
                        put("destination", "oci:$layout:v1")
                        putJsonArray("platforms") { add(JsonPrimitive("linux/amd64")) }
                    },
                    progressToken = "copy-1",
                )
                withClue(copied.text) { copied.isError.shouldBeFalse() }
                copied.structured.str("action") shouldBe "pulled"
                copied.structured.str("blobs").toInt() shouldBe 2
                Files.exists(layout.resolve("index.json")).shouldBeTrue()

                val progress = client.notifications.filter { it.str("method") == "notifications/progress" }.map { obj(it["params"]) }
                progress.shouldNotBeEmpty()
                progress.forEach { it.str("progressToken") shouldBe "copy-1" }
                progress.map { it.str("progress").toDouble() }.zipWithNext().forEach { (a, b) -> (b > a).shouldBeTrue() }
                progress.last().str("message") shouldContain "pulled"
            }
        }
    }

    @Test
    fun `sync, mutate, index_create and delete change the registry`() {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            registry.tagImage("app", "arm", Platform("linux", "arm64"))
            val app = "${registry.authority}/app"
            client().use { client ->
                val synced = client.callTool(
                    "sync",
                    args {
                        put("source", app)
                        put("destination", "${registry.authority}/mirror")
                        put("all", true)
                    },
                    progressToken = "sync",
                )
                withClue(synced.text) { synced.isError.shouldBeFalse() }
                synced.structured.getValue("tags").jsonArray.size shouldBe 2
                synced.text shouldContain "synced 2 tags"
                registry.manifest("mirror", "1").shouldNotBeNull()
                registry.manifest("mirror", "arm").shouldNotBeNull()

                val mutated = client.callTool(
                    "mutate",
                    args {
                        put("image", "$app:1")
                        put("tag", "$app:labelled")
                        putJsonArray("labels") { add(JsonPrimitive("org.example=yes")) }
                    },
                )
                withClue(mutated.text) { mutated.isError.shouldBeFalse() }
                mutated.structured.str("digest") shouldStartWith "sha256:"
                registry.manifest("app", "labelled").shouldNotBeNull()

                val index = client.callTool(
                    "index_create",
                    args {
                        put("destination", "$app:multi")
                        putJsonArray("sources") {
                            add(JsonPrimitive("$app:1"))
                            add(JsonPrimitive("$app:arm"))
                        }
                    },
                )
                withClue(index.text) { index.isError.shouldBeFalse() }
                index.structured.str("manifestsCount") shouldBe "2"
                registry.manifest("app", "multi").shouldNotBeNull()

                val deleted = client.callTool("delete", args { put("target", "${registry.authority}/mirror:arm") })
                withClue(deleted.text) { deleted.isError.shouldBeFalse() }
                deleted.structured.str("deleted") shouldBe "true"
                registry.manifest("mirror", "arm").shouldBeNull()
                registry.manifest("mirror", "1").shouldNotBeNull()
            }
        }
    }

    @Test
    fun `no path argument reads stdin, which carries the protocol`() {
        client().use { client ->
            val calls = listOf(
                "inspect" to args {
                    put("image", "localhost:1/a:1")
                    put("authfile", "-")
                },
                "inspect" to args { put("image", "docker-archive:-") },
                "mutate" to args {
                    put("image", "localhost:1/a:1")
                    putJsonArray("appendLayers") { add(JsonPrimitive("-")) }
                },
                "artifact_push" to args {
                    put("reference", "localhost:1/a:1")
                    putJsonArray("files") { add(JsonPrimitive("-")) }
                },
                "copy" to args {
                    put("source", "localhost:1/a:1")
                    put("destination", "oci:/tmp/x")
                    put("authfile", "-")
                },
            )
            calls.forEach { (tool, arguments) ->
                val result = client.callTool(tool, arguments)
                withClue("$tool $arguments: ${result.text}") {
                    result.isError.shouldBeTrue()
                    result.structured.str("error") shouldBe "usage_error"
                    result.structured.str("message") shouldContain "stdin carries the MCP protocol"
                }
            }
        }
    }

    @Test
    fun `dry runs of the write tools validate without changing anything`(@TempDir dir: Path) {
        client().use { client ->
            val copy =
                client.callTool(
                    "copy",
                    args {
                        put("source", "oci:${writeLayout(dir.resolve("layout"))}")
                        put("destination", "oci:${dir.resolve("copy")}")
                        put("dryRun", true)
                    },
                )
            withClue(copy.text) { copy.structured.str("action") shouldBe "dry-run" }
            copy.structured.str("manifests") shouldBe "1"
            copy.structured.str("blobs") shouldBe "2"
            dir.resolve("copy").toFile().exists().shouldBeFalse()
            MiniRegistry().use { registry ->
                registry.tagImage("a", "1", Platform("linux", "amd64"))
                registry.tagImage("a", "same", Platform("linux", "amd64"))
                val digest = Digest.of(registry.manifest("a", "1")!!.second).toString()
                // a dry run resolves the target like the real run, so it names what would go
                val delete = client.callTool(
                    "delete",
                    args {
                        put("target", "${registry.authority}/a:1")
                        put("dryRun", true)
                    },
                )
                withClue(delete.text) { delete.structured.str("deleted") shouldBe "false" }
                delete.structured.str("digest") shouldBe digest
                delete.structured.getValue("otherTags").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("same")
                registry.manifest("a", "1").shouldNotBeNull()
                val mutate = client.callTool(
                    "mutate",
                    args {
                        put("image", "${registry.authority}/a:1")
                        putJsonArray("labels") { add(JsonPrimitive("a=b")) }
                        put("dryRun", true)
                    },
                )
                mutate.text shouldContain "DRY-RUN: would mutate"
                mutate.structured.str("sourceDigest") shouldBe digest
                val missing = client.callTool(
                    "delete",
                    args {
                        put("target", "${registry.authority}/a:nope")
                        put("dryRun", true)
                    },
                )
                missing.structured.str("error") shouldBe "not_found"
            }
            val index = client.callTool(
                "index_create",
                args {
                    put("destination", "localhost:1/a:multi")
                    putJsonArray("sources") { add(JsonPrimitive("localhost:1/a:amd64")) }
                    put("dryRun", true)
                },
            )
            index.structured.str("manifestsCount") shouldBe "1"
        }
    }

    @Test
    fun `dive analyses an OCI layout and checks the thresholds`(@TempDir dir: Path) {
        val layout = writeLayout(dir.resolve("layout"))
        client().use { client ->
            val passing = client.callTool("dive", args { put("image", "oci:$layout") }, progressToken = "dive")
            withClue(passing.text) { passing.isError.shouldBeFalse() }
            passing.structured.str("passed") shouldBe "true"
            obj(passing.structured["analysis"]).getValue("layers").jsonArray.size shouldBe 1

            val failing = client.callTool(
                "dive",
                args {
                    put("image", "oci:$layout")
                    put("lowestEfficiency", 101.0)
                },
            )
            failing.structured.str("passed") shouldBe "false"
            failing.structured.getValue("failures").jsonArray.size shouldBe 1
            failing.text shouldContain "FAIL"
        }
    }

    @Test
    fun `inspect reads an OCI layout without a registry in every mode`(@TempDir dir: Path) {
        val layout = writeLayout(dir.resolve("layout"))
        client().use { client ->
            val summary = client.callTool("inspect", args { put("image", "oci:$layout") })
            withClue(summary.text) { summary.isError.shouldBeFalse() }
            summary.structured.str("digest") shouldStartWith "sha256:"
            summary.structured.getValue("layers").jsonArray.size shouldBe 1
            summary.structured.containsKey("history") shouldBe false

            val withHistory = client.callTool(
                "inspect",
                args {
                    put("image", "oci:$layout")
                    put("history", true)
                },
            )
            withHistory.isError.shouldBeFalse()

            for (mode in listOf("digest", "raw", "config")) {
                val result = client.callTool(
                    "inspect",
                    args {
                        put("image", "oci:$layout")
                        put("mode", mode)
                    },
                )
                withClue("$mode: ${result.text}") { result.isError.shouldBeFalse() }
            }

            val referrers = client.callTool(
                "inspect",
                args {
                    put("image", "oci:$layout")
                    put("mode", "referrers")
                },
            )
            referrers.isError.shouldBeTrue()
        }
    }

    @Test
    fun `inspect estimates uncompressed sizes from the gzip trailers only on request`(@TempDir dir: Path) {
        val content = "a".repeat(50_000)
        val layout = writeTestLayout(dir.resolve("gz")) {
            gzip = true
            layer { file("big.txt", content) }
        }
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            client().use { client ->
                val plain = client.callTool("inspect", args { put("image", "oci:$layout") })
                plain.structured.containsKey("uncompressedSizeBytes") shouldBe false

                val sized = client.callTool(
                    "inspect",
                    args {
                        put("image", "oci:$layout")
                        put("uncompressedSize", true)
                    },
                )
                withClue(sized.text) { sized.isError.shouldBeFalse() }
                val uncompressed = sized.structured.str("uncompressedSizeBytes").toLong()
                uncompressed shouldBeGreaterThan content.length.toLong()
                uncompressed shouldBeGreaterThan sized.structured.str("compressedSizeBytes").toLong()
                sized.text shouldContain "uncompressed"

                // a registry layer is sized with a range request; the test layers are not gzip, so the estimate is unknown
                val remote = client.callTool(
                    "inspect",
                    args {
                        put("image", "${registry.authority}/app:1")
                        put("uncompressedSize", true)
                    },
                )
                withClue(remote.text) { remote.isError.shouldBeFalse() }
            }
        }
    }

    @Test
    fun `a copy dry run plans the transfer from manifests only`() {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            client().use { client ->
                val plan = client.callTool(
                    "copy",
                    args {
                        put("source", "${registry.authority}/app:1")
                        put("destination", "${registry.authority}/mirror:1")
                        put("dryRun", true)
                    },
                )
                withClue(plan.text) { plan.isError.shouldBeFalse() }
                plan.structured.str("manifests") shouldBe "1"
                plan.structured.str("blobs").toInt() shouldBeGreaterThan 0
                plan.structured.str("transferredBytes").toLong() shouldBeGreaterThan 0L
                registry.blobReads shouldBe 0
                registry.manifest("mirror", "1").shouldBeNull()
            }
        }
    }

    @Test
    fun `list filters tags by regex and by the digest they point to, and caps the names`() {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1.0", Platform("linux", "amd64"))
            registry.tagImage("app", "2.0", Platform("linux", "arm64"))
            val (type, bytes) = registry.manifest("app", "2.0").shouldNotBeNull()
            registry.putManifest("app", "latest", type, bytes)
            val repository = "${registry.authority}/app"
            client().use { client ->
                fun tags(result: JsonObject) = result.structured.getValue("tags").jsonArray.map { it.jsonPrimitive.content }

                val regex = client.callTool(
                    "list",
                    args {
                        put("target", repository)
                        put("tagRegex", "^[0-9]")
                    },
                )
                withClue(regex.text) { tags(regex) shouldContainExactlyInAnyOrder listOf("1.0", "2.0") }

                val latest = client.callTool(
                    "list",
                    args {
                        put("target", repository)
                        put("digest", Digest.of(bytes).toString())
                    },
                )
                withClue(latest.text) { tags(latest) shouldContainExactlyInAnyOrder listOf("2.0", "latest") }

                val capped = client.callTool(
                    "list",
                    args {
                        put("target", repository)
                        put("maxResults", 1)
                    },
                )
                tags(capped).size shouldBe 1
                capped.structured.str("total") shouldBe "3"
                capped.structured.str("truncated") shouldBe "2"

                val badDigest = client.callTool(
                    "list",
                    args {
                        put("target", repository)
                        put("digest", "nope")
                    },
                )
                badDigest.isError.shouldBeTrue()
                val catalogFilter = client.callTool(
                    "list",
                    args {
                        put("target", registry.authority)
                        put("tagRegex", "x")
                    },
                )
                catalogFilter.isError.shouldBeTrue()
            }
        }
    }

    @Test
    fun `list explains that Docker Hub has no catalog`() {
        client().use { client ->
            val result = client.callTool("list", args { put("target", "docker.io") })
            result.isError.shouldBeTrue()
            result.text shouldContain "catalog"
        }
    }

    @Test
    fun `dive answers compactly with shortened commands and the largest wasted paths`(@TempDir dir: Path) {
        val layout = writeTestLayout(dir.resolve("waste")) {
            history = listOf("/bin/sh -c #(nop)   COPY   big.bin /", "/bin/sh -c echo  replaced")
            layer { file("big.bin", "x".repeat(5_000)) }
            layer { file("big.bin", "y".repeat(10)) }
        }
        client().use { client ->
            val result = client.callTool("dive", args { put("image", "oci:$layout") })
            withClue(result.text) { result.isError.shouldBeFalse() }
            val analysis = obj(result.structured["analysis"])
            val layers = analysis.getValue("layers").jsonArray.map { it.jsonObject }
            layers.map { it.str("command") } shouldContainExactly listOf("COPY big.bin /", "echo replaced")
            layers.forEach { it.str("digest").length shouldBe SHORT_DIGEST_LENGTH }
            analysis.getValue("wastedPaths").jsonArray.size shouldBe 1
            result.structured.str("wastedPathCount") shouldBe "1"
        }
    }

    @Test
    fun `failures become error results with the structured error of --json`(@TempDir dir: Path) {
        MiniRegistry().use { registry ->
            client().use { client ->
                val missing = client.callTool("inspect", args { put("image", "${registry.authority}/app:nope") })
                missing.isError.shouldBeTrue()
                missing.structured.str("error") shouldBe "not_found"
                missing.structured.str("hint") shouldContain "does not exist"
                missing.structured.str("exitCode") shouldBe "1"

                val usage = client.callTool(
                    "inspect",
                    args {
                        put("image", "localhost:1/a:1")
                        put("mode", "bogus")
                    },
                )
                usage.structured.str("error") shouldBe "usage_error"
                usage.structured.str("message") shouldContain "summary"

                val wrongType = client.callTool(
                    "list",
                    args {
                        put("target", "localhost:1/a")
                        put("limit", "ten")
                    },
                )
                wrongType.structured.str("message") shouldContain "integer"

                val missingArg = client.callTool("copy", args { put("source", "localhost:1/a:1") })
                missingArg.structured.str("message") shouldContain "'destination'"

                val stdout = client.callTool(
                    "copy",
                    args {
                        put("source", "localhost:1/a:1")
                        put("destination", "-")
                    },
                )
                stdout.structured.str("message") shouldContain "stdout carries the MCP protocol"

                val file = client.callTool("inspect", args { put("image", dir.resolve("missing.tar").toString()) })
                file.structured.str("error") shouldBe "execution_error"
                file.structured.str("hint") shouldContain "docker://"

                val unknown = client.callToolResponse("frobnicate")
                withClue(unknown.toString()) { unknown.containsKey("result").shouldBeFalse() }
                obj(unknown["error"]).str("message") shouldContain "Tool not found: frobnicate"
            }
        }
    }

    @Test
    fun `notifications cancelled stops the running operation and the server keeps serving`(@TempDir dir: Path) {
        assumeTrue(EndlessFifo.supported, "needs mkfifo")
        MiniRegistry().use { registry ->
            registry.tagImage("app", "latest", Platform("linux", "amd64"))
            val layer = EndlessFifo(dir.resolve("layer.tar"), "xx".encodeToByteArray())
            val tempDirectory = Path.of(System.getProperty("java.io.tmpdir"))
            val tempLayers = {
                Files.list(tempDirectory).use { files ->
                    files.filter { it.fileName.toString().startsWith("kirc-layer-") }.toList().toSet()
                }
            }
            val before = tempLayers()
            try {
                client().use { client ->
                    val id = client.sendToolCall(
                        "mutate",
                        args {
                            put("image", "${registry.authority}/app:latest")
                            putJsonArray("appendLayers") { add(JsonPrimitive(layer.path.toString())) }
                        },
                    )
                    layer.awaitConsuming().shouldBeTrue()

                    client.cancel(id)
                    val deadline = System.nanoTime() + 20_000_000_000L
                    while (tempLayers() != before && System.nanoTime() < deadline) Thread.sleep(50)
                    withClue("the cancelled gzip left its temp layer behind") { tempLayers() shouldBe before }

                    client.request("ping").getValue("result").jsonObject.isEmpty().shouldBeTrue()
                    withClue("a cancelled request gets no response") {
                        client.lines.none { it.contains("\"id\":$id") }.shouldBeTrue()
                    }
                }
            } finally {
                layer.close()
            }
        }
    }

    @Test
    fun `the session ends when the client closes stdin`() {
        McpTestClient().use { client ->
            val job = client.start(kircMcpServer(readOnly = false))
            client.initialize()
            client.closeInput()
            val deadline = System.nanoTime() + 20_000_000_000L
            while (job.isActive && System.nanoTime() < deadline) Thread.sleep(20)
            job.isActive.shouldBeFalse()
        }
    }

    @Test
    fun `list reports the tags of a repository and its details`() {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            registry.tagImage("app", "2", Platform("linux", "arm64"))
            client().use { client ->
                val tags = client.callTool("list", args { put("target", "${registry.authority}/app") })
                withClue(tags.text) { tags.isError.shouldBeFalse() }
                tags.structured.getValue("tags").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("2", "1")
                tags.structured["details"].shouldBeNull()

                val detailed = client.callTool(
                    "list",
                    args {
                        put("target", "${registry.authority}/app")
                        put("details", true)
                    },
                )
                val rows = detailed.structured.getValue("details").jsonArray
                rows.size shouldBe 2
                (rows[0].jsonObject.str("tag")) shouldBe "2"

                val catalog = client.callTool("list", args { put("target", registry.authority) })
                catalog.structured.getValue("repositories").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("app")
            }
        }
    }

    private companion object {
        fun writeLayout(layout: Path): Path = writeTestLayout(layout)

        val READ_ONLY_TOOLS = listOf(
            "version", "inspect", "list", "dive", "diff", "analyze_packages", "analyze_files", "analyze_file", "artifact_sbom",
            "scan", "artifact_provenance", "verify", "artifact_list", "artifact_show", "artifact_cat", "artifact_cache",
        )
        val WRITE_TOOLS = listOf("copy", "sync", "tag", "delete", "mutate", "index_create", "artifact_push", "artifact_rm")
    }
}
