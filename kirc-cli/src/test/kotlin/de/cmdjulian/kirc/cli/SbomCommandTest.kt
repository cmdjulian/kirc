package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.SbomRequest
import de.cmdjulian.kirc.cli.service.imageSbom
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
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
    fun `generates the SBOM from the layers when none is attached`() {
        val run = runKirc("sbom", "--format", "plain", "oci:${writeAlpineLayout(dir.resolve("plain"))}")

        run.status shouldBe 0
        val lines = run.out.lines()
        lines[0] shouldStartWith "source: generated ("
        lines[0] shouldContain "no attached SBOM found"
        lines[1] shouldBe "os: Alpine Linux v3.20"
        run.out shouldContain "apk libssl3 3.3.1-r0  /lib/apk/db/installed"
        run.out shouldContain "apk zlib 1.3.1-r1"
    }

    @Test
    fun `the rich view shows the source, the counts per ecosystem and a package table`() {
        val run = runKirc("sbom", "oci:${writeAlpineLayout(dir.resolve("rich"))}")

        run.status shouldBe 0
        run.out shouldContain "SBOM"
        run.out shouldContain "generated from 2 layers"
        run.out shouldContain "Alpine Linux v3.20"
        run.out shouldContain "apk 3"
        run.out shouldContain "Packages (3)"
        run.out shouldContain "all found in /lib/apk/db/installed"
        run.out shouldContain "libssl3"
        run.out shouldContain "3.3.1-r0"
        runKirc("sbom", "--package", "nothing-like-it", "oci:${writeAlpineLayout(dir.resolve("rich-none"))}").out shouldContain
            "no package named like 'nothing-like-it'"
        runKirc("sbom", "--format", "plain", "--json", "oci:${writeAlpineLayout(dir.resolve("rich-both"))}").status shouldBe 2
    }

    @Test
    fun `prefers the attached BuildKit SBOM and --generate forces generation`() {
        val layout = attested()

        val attached = runKirc("sbom", "--format", "plain", "oci:$layout").out
        attached shouldStartWith "source: attached-sbom (BuildKit attestation sha256:"
        attached shouldContain "(https://spdx.dev/Document), spdx-2.3)"
        attached shouldNotContain "libssl3 3.3.1-r0"

        val generated = runKirc("sbom", "--format", "plain", "--generate", "oci:$layout").out
        generated shouldContain "source: generated ("
        generated shouldContain "generated on request"
        generated shouldContain "apk libssl3 3.3.1-r0"
    }

    @Test
    fun `finds the attached SBOM of a registry image through its index`() {
        MiniRegistry().use { registry ->
            val reference = pushLayout(registry, attested(), "sbom/app", "1")

            val json = Json.parseToJsonElement(runKirc("sbom", "--json", "--insecure", reference).out).jsonObject

            json.getValue("sbomSource").jsonPrimitive.content shouldBe "attached-sbom"
            json.getValue("format").jsonPrimitive.content shouldBe "spdx-2.3"
            json.getValue("platform").jsonPrimitive.content shouldBe "linux/amd64"
            json.getValue("source").jsonPrimitive.content shouldContain "BuildKit attestation"
            json.getValue("packageCount").jsonPrimitive.content.toInt() shouldBe json.getValue("packages").jsonArray.size
        }
    }

    @Test
    fun `--package filters exact matches first and --json is compact`() {
        val image = "oci:${writeAlpineLayout(dir.resolve("filter"))}"

        val table = runKirc("sbom", "--format", "plain", "--package", "openssl", image).out
        table shouldContain "apk libcrypto3 3.3.1-r0"
        table shouldContain "apk libssl3 3.3.1-r0"
        table shouldNotContain "zlib"

        val json = Json.parseToJsonElement(runKirc("sbom", "--json", "--package", "zlib", image).out).jsonObject
        json.getValue("packages").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content } shouldContainExactly listOf("zlib")
        json.getValue("sbomSource").jsonPrimitive.content shouldBe "generated"
        json.getValue("os").jsonObject.getValue("id").jsonPrimitive.content shouldBe "alpine"

        runKirc("sbom", "--format", "plain", "--package", "nothing-like-it", image).stderr shouldContain
            "no package named like 'nothing-like-it'"
    }

    @Test
    fun `--format cyclonedx prints a CycloneDX 1_6 document`() {
        val json =
            Json.parseToJsonElement(runKirc("sbom", "--format", "cyclonedx", "oci:${writeAlpineLayout(dir.resolve("cdx"))}").out).jsonObject

        json.getValue("bomFormat").jsonPrimitive.content shouldBe "CycloneDX"
        json.getValue("specVersion").jsonPrimitive.content shouldBe "1.6"
        json.getValue("components").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content } shouldContainExactly
            listOf("alpine", "libssl3", "libcrypto3", "zlib")
    }

    @Test
    fun `--json and --format exclude each other and an empty package is refused`(): Unit = runBlocking {
        val image = "oci:${writeAlpineLayout(dir.resolve("usage"))}"
        runKirc("sbom", "--json", "--format", "cyclonedx", image).status shouldBe 2
        runKirc("sbom", "--format", "spdx", image).status shouldBe 2
        shouldThrow<InvalidRequestException> { imageSbom(SbomRequest(image, packageName = " ")) }
        runKirc("sbom", "dir:/tmp/x").stderr shouldContain "dir: layouts are not supported"
    }

    @Test
    fun `an attestation that is no readable SBOM is noted and the SBOM generated`() {
        val layout = writeAlpineLayout(dir.resolve("broken"))
        attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to """{"not":"an sbom"}""".encodeToByteArray()))

        val out = runKirc("sbom", "--format", "plain", "oci:$layout").out

        out shouldContain "source: generated ("
        out shouldContain "note: BuildKit attestation sha256:"
        out shouldContain "is no SBOM kirc can read"
    }

    @Test
    fun `an attached SBOM without packages is skipped`() {
        val layout = writeAlpineLayout(dir.resolve("empty"))
        val empty = """{"spdxVersion":"SPDX-2.3","packages":""" +
            """[{"SPDXID":"SPDXRef-x","name":"sha256:1","primaryPackagePurpose":"CONTAINER"}]}"""
        attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to empty.encodeToByteArray()))

        val out = runKirc("sbom", "--format", "plain", "oci:$layout").out

        out shouldContain "source: generated ("
        out shouldContain "lists no packages, skipped"
    }

    @Test
    fun `the result carries the platform and the package search`(): Unit = runBlocking {
        val result = imageSbom(SbomRequest("oci:${writeAlpineLayout(dir.resolve("service"))}", packageName = "libssl3"))

        result.platform shouldBe "linux/amd64"
        result.search.shouldNotBeNull().exact.map { it.name } shouldContainExactly listOf("libssl3")
        result.source.layers.size shouldBe 2
    }
}
