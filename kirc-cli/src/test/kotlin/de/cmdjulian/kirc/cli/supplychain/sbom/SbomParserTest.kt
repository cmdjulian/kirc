package de.cmdjulian.kirc.cli.supplychain.sbom

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Base64
import java.util.UUID

class SbomParserTest {
    private fun resource(name: String): ByteArray =
        checkNotNull(SbomParserTest::class.java.getResourceAsStream("/supplychain/sbom/$name")) {
            "missing fixture $name"
        }.use { it.readAllBytes() }

    @Test
    fun `parses the in-toto SPDX attestation Docker buildkit attaches (alpine 3_20, trimmed)`() {
        val sbom = parseSbom(resource("alpine-3.20-buildkit-spdx.intoto.json"), "attestation")

        sbom.format shouldBe "spdx-2.3"
        sbom.os shouldBe OsRelease("alpine", "3.20")
        sbom.packages.map { it.name } shouldContainExactly listOf(
            "alpine-baselayout-data",
            "alpine-baselayout",
            "alpine-keys",
            "apk-tools",
            "busybox-binsh",
            "libssl3",
            "openssl",
        )
        val ssl = sbom.packages.single { it.name == "libssl3" }
        ssl.type shouldBe "apk"
        ssl.version shouldBe "3.3.7-r0"
        ssl.purl shouldBe "pkg:apk/alpine/libssl3@3.3.7-r0?os_name=alpine&os_version=3.20"
        sbom.packages.first().licenses shouldContainExactly listOf("GPL-2.0-only")
    }

    @Test
    fun `parses a syft SPDX 2_3 document (cosign release, trimmed)`() {
        val sbom = parseSbom(resource("cosign-syft-spdx.json"), "cosign.spdx.json")

        sbom.packages shouldHaveSize 5
        val auth = sbom.packages.single { it.name == "cloud.google.com/go/auth" }
        auth.type shouldBe "golang"
        auth.version shouldBe "v0.24.1"
        auth.licenses shouldContainExactly listOf("Apache-2.0")
        auth.location shouldBe "/cosign-linux-amd64"
    }

    @Test
    fun `parses a CycloneDX 1_6 document with evidence licenses (Trivy release, trimmed)`() {
        val sbom = parseSbom(resource("trivy-cyclonedx-1.6.json"), "trivy.cdx.json")

        sbom.format shouldBe "cyclonedx-1.6"
        sbom.packages shouldHaveSize 4
        sbom.packages.all { it.type == "golang" && it.licenses.isNotEmpty() } shouldBe true
    }

    @Test
    fun `parses nested CycloneDX components, the OS component, versioned predicates and DSSE envelopes`() {
        val bom = """
            {"bomFormat":"CycloneDX","specVersion":"1.5","components":[
              {"type":"operating-system","name":"debian","version":"12"},
              {"type":"library","name":"app","version":"1.0","purl":"pkg:maven/com.example/app@1.0",
               "licenses":[{"expression":"Apache-2.0 OR MIT"}],
               "components":[{"type":"library","group":"org.slf4j","name":"slf4j-api","version":"2.0.9","purl":"pkg:maven/org.slf4j/slf4j-api@2.0.9"}]},
              {"type":"library","name":"libc6","version":"2.36-9","purl":"pkg:deb/debian/libc6@2.36-9?arch=amd64&distro=debian-12&upstream=glibc",
               "properties":[{"name":"syft:location:0:path","value":"/var/lib/dpkg/status"}]},
              {"type":"file","name":"/etc/passwd"}
            ]}
        """.trimIndent()
        val statement = """{"_type":"https://in-toto.io/Statement/v1","predicateType":"https://cyclonedx.org/bom/v1.5",""" +
            """"subject":[],"predicate":$bom}"""
        val envelope = """{"payloadType":"application/vnd.in-toto+json","payload":"${Base64.getEncoder().encodeToString(
            statement.toByteArray(),
        )}","signatures":[]}"""

        val sbom = parseSbom(envelope.toByteArray(), "dsse")

        sbom.os shouldBe OsRelease("debian", "12")
        sbom.packages.map { "${it.namespace}:${it.name}" } shouldContainExactly
            listOf("com.example:app", "org.slf4j:slf4j-api", "null:libc6")
        sbom.packages[0].licenses shouldContainExactly listOf("Apache-2.0 OR MIT")
        val libc = sbom.packages[2]
        libc.sourceName shouldBe "glibc"
        libc.arch shouldBe "amd64"
        libc.location shouldBe "/var/lib/dpkg/status"
    }

    @Test
    fun `a package listed with and without its location is one package (Chainguard SPDX)`() {
        val spdx = """
            {"spdxVersion":"SPDX-2.3","packages":[
              {"SPDXID":"a","name":"ca-certificates-bundle","versionInfo":"20261118-r0",
               "externalRefs":[{"referenceCategory":"PACKAGE-MANAGER","referenceType":"purl","referenceLocator":"pkg:apk/wolfi/ca-certificates-bundle@20261118-r0"}]},
              {"SPDXID":"b","name":"ca-certificates-bundle","versionInfo":"20261118-r0","sourceInfo":"acquired package info from APK DB: /.PKGINFO",
               "externalRefs":[{"referenceCategory":"PACKAGE-MANAGER","referenceType":"purl","referenceLocator":"pkg:apk/wolfi/ca-certificates-bundle@20261118-r0"}]},
              {"SPDXID":"c","name":"lib","versionInfo":"1.0","externalRefs":[{"referenceCategory":"PACKAGE-MANAGER","referenceType":"purl","referenceLocator":"pkg:npm/lib@1.0"}]}
            ]}
        """.trimIndent()

        val document = parseSbom(spdx.toByteArray(), "chainguard")

        document.packages.map { it.name } shouldContainExactly listOf("ca-certificates-bundle", "lib")
        document.packages[0].location shouldBe "/.PKGINFO"
        val twice = SbomDocument(
            "x",
            "x",
            listOf(SbomPackage("app", "1", "maven", location = "/a.jar"), SbomPackage("app", "1", "maven", location = "/b.jar")),
        )
        // the same package at two locations stays two
        twice.withoutDuplicates().packages.size shouldBe 2
        val merged = SbomDocument(
            "x",
            "x",
            listOf(SbomPackage("zlib", "1.3", "apk"), SbomPackage("zlib", "1.3", "apk", location = "/lib/apk/db/installed")),
        ).withoutDuplicates().packages.single()
        merged.location shouldBe "/lib/apk/db/installed"
    }

    @Test
    fun `rejects documents that are no SBOM`() {
        shouldThrow<SbomFormatException> {
            parseSbom("""{"predicateType":"https://slsa.dev/provenance/v0.2","predicate":{}}""".toByteArray(), "x")
        }
            .message shouldContain "slsa"
        shouldThrow<SbomFormatException> { parseSbom("not json".toByteArray(), "x") }
        shouldThrow<SbomFormatException> { parseSbom("""{"hello":1}""".toByteArray(), "x") }
    }

    @Test
    fun `parses and renders purls`() {
        val purl = Purl.parse("pkg:npm/%40types/node@20.1.0?b=2&a=1#sub/path")!!

        purl.namespace shouldBe "@types"
        purl.name shouldBe "node"
        purl.version shouldBe "20.1.0"
        purl.toString() shouldBe "pkg:npm/%40types/node@20.1.0?a=1&b=2#sub/path"
        Purl.parse("pkg:deb/debian/libc6@2.36-9%2Bdeb12u7?arch=amd64")!!.version shouldBe "2.36-9+deb12u7"
        Purl("rpm", "rhel", "openssl-libs", "1:3.0.7-27.el9", mapOf("arch" to "x86_64")).toString() shouldBe
            "pkg:rpm/rhel/openssl-libs@1:3.0.7-27.el9?arch=x86_64"
        Purl.parse("not-a-purl") shouldBe null
    }

    @Test
    fun `writes a CycloneDX 1_6 document`() {
        val document = SbomDocument(
            "generated",
            "docker.io/library/alpine:3.20",
            listOf(
                SbomPackage(
                    "musl",
                    "1.2.5-r0",
                    "apk",
                    "pkg:apk/alpine/musl@1.2.5-r0",
                    listOf("MIT"),
                    "/lib/apk/db/installed",
                    arch = "x86_64",
                ),
                SbomPackage("musl", "1.2.5-r0", "apk", "pkg:apk/alpine/musl@1.2.5-r0", listOf("MIT"), "/other/installed"),
                SbomPackage("app", "1.0", "maven", "pkg:maven/com.example/app@1.0", namespace = "com.example"),
            ),
            OsRelease("alpine", "3.20.3", "Alpine Linux v3.20"),
        )

        val bom = toCycloneDx(document, "2.0.0", Instant.parse("2026-12-16T10:00:00.5Z"), UUID(0, 1))

        bom["bomFormat"] shouldBe JsonPrimitive("CycloneDX")
        bom["specVersion"] shouldBe JsonPrimitive("1.6")
        bom["serialNumber"] shouldBe JsonPrimitive("urn:uuid:00000000-0000-0000-0000-000000000001")
        val metadata = bom.getValue("metadata").jsonObject
        metadata["timestamp"] shouldBe JsonPrimitive("2026-12-16T10:00:00Z")
        metadata.getValue("component").jsonObject["type"] shouldBe JsonPrimitive("container")
        val components = bom.getValue("components").jsonArray.map { it.jsonObject }
        components.map { it.getValue("type").jsonPrimitive.content } shouldContainExactly
            listOf("operating-system", "library", "library", "library")
        val refs = components.map { it.getValue("bom-ref").jsonPrimitive.content }
        refs.toSet() shouldHaveSize refs.size
        components[1].getValue("licenses") shouldBe Json.parseToJsonElement("""[{"license":{"name":"MIT"}}]""")
        val properties = components[1].getValue("properties") as JsonArray
        properties.map { (it as JsonObject).getValue("name").jsonPrimitive.content } shouldContainExactly
            listOf("kirc:location", "kirc:arch", "kirc:type")
        components[3]["group"] shouldBe JsonPrimitive("com.example")
        // the whole document reads back through the parser
        parseSbom(bom.toString().toByteArray(), "roundtrip").packages shouldHaveSize 3

        val compact = compactPackageJson(document)
        compact["packageCount"] shouldBe JsonPrimitive(3)
    }
}
