package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.CHART
import de.cmdjulian.kirc.cli.artifactRegistry
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

@Timeout(120)
class ArtifactToolsTest {
    private fun args(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("insecure", true)
        block()
    }

    private fun <T> client(readOnly: Boolean = true, block: (McpTestClient) -> T): T = McpTestClient().use { client ->
        client.start(kircMcpServer(readOnly))
        client.initialize()
        block(client)
    }

    private fun McpTestClient.ok(name: String, arguments: JsonObject): JsonObject = callTool(name, arguments).also {
        withClue(it.toString()) { it.isError.shouldBeFalse() }
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    @Test
    fun `artifact_list returns every attached artifact with its kind and origin`() {
        artifactRegistry { registry, image ->
            client { client ->
                val result = client.ok("artifact_list", args { put("image", "${registry.authority}/app:1") })
                result.text shouldContain "1 sbom"
                val entries = result.structured.getValue("entries").jsonArray.map { it.jsonObject }
                entries.map { it.str("kind") to it.str("origin") } shouldContainExactlyInAnyOrder
                    listOf("sbom" to "referrer", "signature" to "cosign-tag", "cache" to "config")
                entries.first { it.str("kind") == "signature" }.str("reference") shouldBe
                    "${registry.authority}/app:sha256-${image.digest.hex}.sig"
            }
        }
    }

    @Test
    fun `artifact_show describes an artifact and refuses an image`() {
        artifactRegistry { registry, _ ->
            client { client ->
                val chart = client.ok("artifact_show", args { put("reference", "${registry.authority}/charts:1.0.0") })
                chart.text shouldContain "Helm chart"
                chart.structured.str("kind") shouldBe "helm"
                chart.structured.getValue("files").jsonArray.single().jsonObject.str("title") shouldBe "demo-1.0.0.tgz"
                // arrays of the config stay arrays: a model reads the maintainers as objects, not as one JSON string
                val config = chart.structured.getValue("config").jsonObject
                config.getValue("maintainers").jsonArray.single().jsonObject.str("name") shouldBe "Ada"
                config.getValue("keywords").jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("web", "demo")
                config.str("name") shouldBe "demo"

                val image = client.callTool("artifact_show", args { put("reference", "${registry.authority}/app:1") })
                image.isError.shouldBeTrue()
                image.text shouldContain "is an image, not an artifact"
            }
        }
    }

    @Test
    fun `artifact_cat returns text, base64 and truncates`() {
        artifactRegistry { registry, _ ->
            client { client ->
                val files = "${registry.authority}/files:v1"
                val text = client.ok(
                    "artifact_cat",
                    args {
                        put("reference", files)
                        put("file", "b.txt")
                    },
                ).structured
                text.str("encoding") shouldBe "text"
                text.str("content") shouldBe "second\n"
                text.str("truncated") shouldBe "false"

                val capped = client.ok(
                    "artifact_cat",
                    args {
                        put("reference", files)
                        put("file", "1")
                        put("maxBytes", 2)
                    },
                ).structured
                capped.str("content") shouldBe "fi"
                capped.str("truncated") shouldBe "true"

                val chart = client.ok("artifact_cat", args { put("reference", "${registry.authority}/charts:1.0.0") }).structured
                chart.str("file") shouldBe "demo-1.0.0.tgz"
                val content = chart.str("content")
                if (chart.str("encoding") ==
                    "base64"
                ) {
                    Base64.getDecoder().decode(content).decodeToString() shouldBe CHART
                } else {
                    content shouldBe CHART
                }

                for (maxBytes in listOf(-1, Int.MAX_VALUE)) {
                    val bad = client.callTool(
                        "artifact_cat",
                        args {
                            put("reference", files)
                            put("file", "1")
                            put("maxBytes", maxBytes)
                        },
                    )
                    bad.isError.shouldBeTrue()
                    bad.structured.str("error") shouldBe "usage_error"
                }

                val ambiguous = client.callTool("artifact_cat", args { put("reference", files) })
                ambiguous.isError.shouldBeTrue()
                ambiguous.text shouldContain "has 2 files"

                // a tar layer asked for as a whole lists its files, a path inside it reads one
                val realChart = "${registry.authority}/charts:2.0.0"
                val listing = client.ok("artifact_cat", args { put("reference", realChart) }).structured
                listing.str("count") shouldBe "4"
                listing.getValue("files").jsonArray.map { it.jsonPrimitive.content } shouldContain "demo/values.yaml"
                listing.containsKey("content") shouldBe false
                val values = client.ok(
                    "artifact_cat",
                    args {
                        put("reference", realChart)
                        put("file", "demo/values.yaml")
                    },
                ).structured
                values.str("content") shouldBe "replicas: 1\n"
                values.str("layer") shouldBe "demo-2.0.0.tgz"
                val raw = client.ok(
                    "artifact_cat",
                    args {
                        put("reference", realChart)
                        put("raw", true)
                        put("maxBytes", 4)
                    },
                ).structured
                raw.str("encoding") shouldBe "base64"
                raw.str("truncated") shouldBe "true"
            }
        }
    }

    @Test
    fun `artifact_cache reads the registry cache and the inline cache`() {
        artifactRegistry { registry, _ ->
            client { client ->
                val registryCache = client.ok("artifact_cache", args { put("reference", "${registry.authority}/app:buildcache") })
                registryCache.structured.str("kind") shouldBe "registry"
                registryCache.text shouldContain "BuildKit registry cache"
                val inline = client.ok("artifact_cache", args { put("reference", "${registry.authority}/app:1") })
                inline.structured.str("kind") shouldBe "inline"
                client.callTool("artifact_cache", args { put("reference", "${registry.authority}/charts:1.0.0") }).isError.shouldBeTrue()
            }
        }
    }

    @Test
    fun `artifact_push attaches a file to an image and artifact_rm removes it`(@TempDir dir: Path) {
        artifactRegistry { registry, image ->
            val file = Files.writeString(dir.resolve("notes.txt"), "hello")
            client(readOnly = false) { client ->
                val app = "${registry.authority}/app"
                val pushed = client.ok(
                    "artifact_push",
                    args {
                        put("reference", app)
                        put("subject", "$app:1")
                        put("artifactType", "application/vnd.example.notes")
                        putJsonArray("files") { add(JsonPrimitive("$file:text/plain")) }
                    },
                )
                pushed.text shouldContain "-> ${image.digest}"
                val digest = pushed.structured.str("digest")
                pushed.structured.str("referrersTag") shouldBe "$app:sha256-${image.digest.hex}"

                val entries = client.ok("artifact_list", args { put("image", "$app:1") }).structured.getValue("entries").jsonArray
                entries.map { it.jsonObject.str("type") } shouldContain "application/vnd.example.notes"

                val dry = client.ok(
                    "artifact_rm",
                    args {
                        put("reference", "$app@$digest")
                        put("dryRun", true)
                    },
                )
                dry.text shouldContain "would delete"
                val removed = client.ok("artifact_rm", args { put("reference", "$app@$digest") })
                removed.structured.str("deleted") shouldBe "true"
                client.ok("artifact_list", args { put("image", "$app:1") }).structured.getValue("entries").jsonArray
                    .map { it.jsonObject.str("type") } shouldNotContain "application/vnd.example.notes"
            }
        }
    }

    @Test
    fun `list details take a chart's creation time from its annotation and leave labels out without wide`() {
        artifactRegistry { registry, _ ->
            client { client ->
                val details = args {
                    put("target", "${registry.authority}/charts")
                    put("details", true)
                }
                val row = client.ok("list", details).structured.getValue("details").jsonArray.map { it.jsonObject }
                    .single { it.str("tag") == "1.0.0" }
                row.str("created") shouldBe "2026-12-01T10:00:00Z"
                row.containsKey("annotations").shouldBeFalse()
                row.containsKey("labels").shouldBeFalse()
                row.containsKey("env").shouldBeFalse()

                val wide = client.ok(
                    "list",
                    args {
                        put("target", "${registry.authority}/charts")
                        put("details", true)
                        put("wide", true)
                    },
                ).structured.getValue("details").jsonArray.map { it.jsonObject }.single { it.str("tag") == "1.0.0" }
                wide.getValue("annotations").jsonObject.str("org.opencontainers.image.created") shouldBe "2026-12-01T10:00:00Z"
            }
        }
    }
}
