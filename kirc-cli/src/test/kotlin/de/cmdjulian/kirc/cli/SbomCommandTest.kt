package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.SbomRequest
import de.cmdjulian.kirc.cli.service.imageSbom
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SbomCommandTest {
    @TempDir
    lateinit var dir: Path

    private val spdx: ByteArray by lazy { resource("/supplychain/sbom/alpine-3.20-buildkit-spdx.intoto.json") }

    private fun resource(name: String): ByteArray = checkNotNull(SbomCommandTest::class.java.getResourceAsStream(name)) { name }.use {
        it.readAllBytes()
    }

    /** The Alpine test image with a BuildKit SPDX attestation (of another Alpine: its packages tell them apart). */
    private fun attested(): Path {
        val layout = writeAlpineLayout(dir.resolve("attested"))
        attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to spdx))
        return layout
    }

    @Test
    fun `without an attached SBOM it fails and points to analyze`() {
        val image = "oci:${writeAlpineLayout(dir.resolve("plain"))}"
        val run = runKirc("artifact", "sbom", "--format", "plain", image)

        run.status shouldBe 1
        run.out shouldBe ""
        run.stderr shouldContain "no SBOM is attached to $image"
        run.stderr shouldContain "hint: kirc analyze packages $image lists the packages detected from its layers"
        runKirc("artifact", "sbom", "--generate", image).status shouldBe 2
    }

    @Test
    fun `the rich view shows the attached source, the counts per ecosystem and a package table`() {
        val image = "oci:${attested()}"
        val run = runKirc("artifact", "sbom", image)

        run.status shouldBe 0
        run.out shouldContain "SBOM"
        run.out shouldContain "attached"
        run.out shouldContain "BuildKit attestation sha256:"
        run.out shouldContain "Packages (7)"
        run.out shouldContain "libssl3"
        run.out shouldNotContain "zlib"
        runKirc("artifact", "sbom", image, "nothing-like-it").out shouldContain "no package named like 'nothing-like-it'"
        runKirc("artifact", "sbom", "--format", "plain", "--json", image).status shouldBe 2
    }

    @Test
    fun `plain lists the packages of the attached BuildKit SBOM, never the layers`() {
        val attached = runKirc("artifact", "sbom", "--format", "plain", "oci:${attested()}").out
        attached shouldStartWith "source: attached-sbom (BuildKit attestation sha256:"
        attached shouldContain "(https://spdx.dev/Document), spdx-2.3)"
        attached shouldNotContain "libssl3 3.3.1-r0"
    }

    @Test
    fun `finds the attached SBOM of a registry image through its index`() {
        MiniRegistry().use { registry ->
            val reference = pushLayout(registry, attested(), "sbom/app", "1")

            val json = Json.parseToJsonElement(runKirc("artifact", "sbom", "--json", "--insecure", reference).out).jsonObject

            json.getValue("source").jsonObject.getValue("kind").jsonPrimitive.content shouldBe "attached-sbom"
            json.getValue("format").jsonPrimitive.content shouldBe "spdx-2.3"
            json.getValue("platform").jsonPrimitive.content shouldBe "linux/amd64"
            json.getValue("source").jsonObject.getValue("description").jsonPrimitive.content shouldContain "BuildKit attestation"
            json.getValue("packageCount").jsonPrimitive.content.toInt() shouldBe json.getValue("packages").jsonArray.size
        }
    }

    @Test
    fun `--package filters exact matches first and --json is compact`() {
        val image = "oci:${attested()}"

        val table = runKirc("artifact", "sbom", "--format", "plain", image, "ssl").out
        table shouldContain "openssl"
        table shouldContain "libssl3"
        table shouldNotContain "busybox"

        val json = Json.parseToJsonElement(runKirc("artifact", "sbom", "--json", image, "libssl3").out).jsonObject
        json.getValue("packages").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content } shouldContainExactly
            listOf("libssl3")
        json.getValue("source").jsonObject.getValue("kind").jsonPrimitive.content shouldBe "attached-sbom"
        // the total of the SBOM, not of the matches
        json.getValue("matchCount").jsonPrimitive.content shouldBe "1"
        json.getValue("packageCount").jsonPrimitive.content.toInt() shouldBeGreaterThan 1

        runKirc("artifact", "sbom", "--format", "plain", image, "nothing-like-it").stderr shouldContain
            "no package named like 'nothing-like-it'"
    }

    @Test
    fun `--format cyclonedx prints the attached SBOM as a CycloneDX 1_6 document`() {
        val json = Json.parseToJsonElement(runKirc("artifact", "sbom", "--format", "cyclonedx", "oci:${attested()}").out).jsonObject

        json.getValue("bomFormat").jsonPrimitive.content shouldBe "CycloneDX"
        json.getValue("specVersion").jsonPrimitive.content shouldBe "1.6"
        json.getValue("components").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }.contains("libssl3") shouldBe true
    }

    @Test
    fun `--json and --format exclude each other and an empty package is refused`(): Unit = runBlocking {
        val image = "oci:${attested()}"
        runKirc("artifact", "sbom", "--json", "--format", "cyclonedx", image).status shouldBe 2
        runKirc("artifact", "sbom", "--format", "spdx", image).status shouldBe 2
        shouldThrow<InvalidRequestException> { imageSbom(SbomRequest(image, packageName = " ")) }
        runKirc("artifact", "sbom", "dir:/tmp/x").stderr shouldContain "missing manifest.json in dir transport"
    }

    @Test
    fun `an attestation that is no readable SBOM is named in the error`() {
        val layout = writeAlpineLayout(dir.resolve("broken"))
        attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to """{"not":"an sbom"}""".encodeToByteArray()))

        val run = runKirc("artifact", "sbom", "--format", "plain", "oci:$layout")

        run.status shouldBe 1
        run.stderr shouldContain "no SBOM is attached to oci:$layout"
        run.stderr shouldContain "BuildKit attestation sha256:"
        // the attestation is named once: "<it> is neither SPDX, CycloneDX ..."
        run.stderr shouldContain "is neither SPDX, CycloneDX nor an in-toto statement"
        Regex("BuildKit attestation sha256:[0-9a-f]+").findAll(run.stderr).count() shouldBe 1
    }

    @Test
    fun `an attached SBOM without packages is skipped`() {
        val layout = writeAlpineLayout(dir.resolve("empty"))
        val empty = """{"spdxVersion":"SPDX-2.3","packages":""" +
            """[{"SPDXID":"SPDXRef-x","name":"sha256:1","primaryPackagePurpose":"CONTAINER"}]}"""
        attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to empty.encodeToByteArray()))

        val run = runKirc("artifact", "sbom", "--format", "plain", "oci:$layout")

        run.status shouldBe 1
        run.stderr shouldContain "lists no packages, skipped"
    }

    @Test
    fun `the result carries the platform and the package search`(): Unit = runBlocking {
        val result = imageSbom(SbomRequest("oci:${attested()}", packageName = "libssl3"))

        result.platform shouldBe "linux/amd64"
        result.search.shouldNotBeNull().exact.map { it.name } shouldContainExactly listOf("libssl3")
        result.source.kind shouldBe "attached-sbom"
    }
}
