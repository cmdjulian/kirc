package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.configText
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ArtifactCommandTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `artifact list finds referrers, cosign tags and the inline cache`() {
        artifactRegistry { registry, image ->
            val host = registry.authority
            val run = runKirc("artifact", "list", "--insecure", "--json", "$host/app:1")
            withClue(run.stderr) { run.status shouldBe 0 }
            val entries = Json.parseToJsonElement(run.out).jsonObject.getValue("entries").jsonArray.map { it.jsonObject }
            fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
            entries.map { it.str("kind") to it.str("origin") } shouldContainExactlyInAnyOrder
                listOf("sbom" to "referrer", "signature" to "cosign-tag", "cache" to "config")
            entries.first { it.getValue("kind").jsonPrimitive.content == "signature" }.getValue("reference").jsonPrimitive.content shouldBe
                "$host/app:sha256-${image.digest.hex}.sig"

            val rich = runKirc("artifact", "list", "--insecure", "$host/app:1").out
            rich shouldContain "Attached (3)"
            rich shouldContain "referrer"
            rich shouldContain "cosign signature"
            rich shouldContain "BuildKit inline cache"
            rich shouldContain "Repository    $host/app"
        }
    }

    @Test
    fun `artifact show names the kind, the files, the config and the annotations`() {
        artifactRegistry { registry, _ ->
            val host = registry.authority
            val chart = runKirc("artifact", "show", "--insecure", "$host/charts:1.0.0")
            withClue(chart.stderr) { chart.status shouldBe 0 }
            chart.out shouldContain "Helm chart"
            chart.out shouldContain "demo-1.0.0.tgz"
            chart.out shouldContain "version"
            chart.out shouldContain "1.0.0"
            chart.out shouldContain "Ada (ada@example.com)"
            chart.out shouldContain "web, demo"

            val json = Json.parseToJsonElement(runKirc("artifact", "show", "--insecure", "--json", "$host/files:v1").out).jsonObject
            json.getValue("kind").jsonPrimitive.content shouldBe "artifact"
            json.getValue("files").jsonArray.map { it.jsonObject.getValue("title").jsonPrimitive.content } shouldBe listOf("a.txt", "b.txt")
            json.getValue("annotations").jsonObject.getValue("org.opencontainers.image.created").jsonPrimitive.content shouldBe
                "2026-12-16T00:00:00Z"
            runKirc("artifact", "show", "--insecure", "$host/app:buildcache").out shouldContain "BuildKit cache"

            val image = runKirc("artifact", "show", "--insecure", "$host/app:1")
            image.status shouldBe 1
            image.stderr shouldContain "is an image, not an artifact"
            image.stderr shouldContain "hint: kirc inspect"
        }
    }

    @Test
    fun `artifact cat prints one file by title, position or digest and asks when there are several`() {
        artifactRegistry { registry, _ ->
            val host = registry.authority
            runKirc("artifact", "cat", "--insecure", "$host/charts:1.0.0").out shouldBe CHART
            runKirc("artifact", "cat", "--insecure", "$host/files:v1", "b.txt").out shouldBe "second\n"
            runKirc("artifact", "cat", "--insecure", "$host/files:v1", "1").out shouldBe "first\n"
            val digest = Digest.of("second\n".encodeToByteArray()).hex.take(10)
            runKirc("artifact", "cat", "--insecure", "$host/files:v1", digest).out shouldBe "second\n"

            val ambiguous = runKirc("artifact", "cat", "--insecure", "$host/files:v1")
            // the artifact exists, the choice is the problem: a failure (1), not a usage error (2)
            ambiguous.status shouldBe 1
            ambiguous.stderr shouldContain "has 2 files:"
            ambiguous.stderr shouldContain "a.txt"
            val missing = runKirc("artifact", "cat", "--insecure", "$host/files:v1", "c.txt")
            missing.status shouldBe 1
            missing.stderr shouldContain "a.txt"
            val position = runKirc("artifact", "cat", "--insecure", "$host/files:v1", "3")
            position.status shouldBe 1
            position.stderr shouldContain "b.txt"
        }
    }

    @Test
    fun `artifact cat reads a file inside a chart by its path or a unique end of it`() {
        artifactRegistry { registry, _ ->
            val chart = "${registry.authority}/charts:2.0.0"
            runKirc("artifact", "cat", "--insecure", chart, "demo/Chart.yaml").out shouldBe "name: demo\n"
            runKirc("artifact", "cat", "--insecure", chart, "deployment.yaml").out shouldBe "kind: Deployment\n"
            // the whole path wins over the end of a longer one
            runKirc("artifact", "cat", "--insecure", chart, "demo/values.yaml").out shouldBe "replicas: 1\n"

            val ambiguous = runKirc("artifact", "cat", "--insecure", chart, "values.yaml")
            ambiguous.status shouldBe 1
            ambiguous.stderr shouldContain "'values.yaml' matches 2 files"
            ambiguous.stderr shouldContain "demo/charts/sub/values.yaml"
            val missing = runKirc("artifact", "cat", "--insecure", chart, "nope.yaml")
            missing.status shouldBe 1
            missing.stderr shouldContain "files inside its archive"
            missing.stderr shouldContain "demo/Chart.yaml"

            val show = runKirc("artifact", "show", "--insecure", chart)
            withClue(show.stderr) { show.status shouldBe 0 }
            show.out shouldContain "Inside the archive (4)"
            show.out shouldContain "demo/templates/deployment.yaml"
        }
    }

    @Test
    fun `artifact list of a layout shows its BuildKit attestations, which show and cat read by kind`() {
        val layout = writeAlpineLayout(dir.resolve("attested"))
        val spdx = checkNotNull(ArtifactCommandTest::class.java.getResourceAsStream(SPDX_RESOURCE)).use { it.readAllBytes() }
        attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to spdx))
        val list = runKirc("artifact", "list", "oci:$layout")
        withClue(list.stderr) { list.status shouldBe 0 }
        list.out shouldContain "sbom"
        list.out shouldContain "BuildKit index"
        list.out shouldNotContain "kirc artifact show|cat"
        runKirc("artifact", "list", "oci:${writeAlpineLayout(dir.resolve("plain"))}").out shouldContain "nothing attached"
    }

    @Test
    fun `artifact list names the predicate of a cosign attestation tag`() {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            val image = Digest.of(registry.manifest("app", "1")!!.second)
            val envelope = registry.putBlob(
                "app",
                "application/vnd.dsse.envelope.v1+json",
                "{}".encodeToByteArray(),
                mapOf("predicateType" to "https://spdx.dev/Document"),
            )
            val config = registry.putBlob("app", MediaTypes.OCI_CONFIG, "{}".encodeToByteArray())
            registry.putManifest(
                "app",
                "sha256-${image.hex}.att",
                MediaTypes.OCI_MANIFEST,
                ImageManifest(MediaTypes.OCI_MANIFEST, config, listOf(envelope)).encode(),
            )
            val run = runKirc("artifact", "list", "--insecure", "--json", "${registry.authority}/app:1")
            withClue(run.stderr) { run.status shouldBe 0 }
            val entry = Json.parseToJsonElement(run.out).jsonObject.getValue("entries").jsonArray.single().jsonObject
            entry.getValue("kind").jsonPrimitive.content shouldBe "sbom"
            entry.getValue("origin").jsonPrimitive.content shouldBe "cosign-tag"
        }
    }

    @Test
    fun `artifact help lists the generic and the interpreting subcommands, sbom and provenance are gone from the root`() {
        val help = runKirc("artifact", "--help").out
        for (command in listOf("list", "show", "cat", "sbom", "provenance")) help shouldContain "  $command"
        runKirc("sbom", "x").status shouldBe 2
        runKirc("provenance", "x").status shouldBe 2
    }

    private companion object {
        const val SPDX_RESOURCE = "/supplychain/sbom/alpine-3.20-buildkit-spdx.intoto.json"
    }

    @Test
    fun `config values read as text`() {
        configText(JsonPrimitive("x")) shouldBe "x"
        configText(Json.parseToJsonElement("""["a","b"]""")) shouldBe "a, b"
        configText(Json.parseToJsonElement("""[{"name":"A","url":"u","tags":["t1","t2"],"x":{"y":1}},{"name":"B"}]""")) shouldBe
            "A (u, t1, t2); B"
        configText(Json.parseToJsonElement("""[{"id":1}]""")) shouldBe """[{"id":1}]"""
    }
}
