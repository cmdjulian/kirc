package de.cmdjulian.kirc.cli.supplychain.osv

import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(60)
class OsvClientTest {
    private val alpine = OsRelease("alpine", "3.20.3", "Alpine Linux v3.20")
    private val libssl = SbomPackage("libssl3", "3.3.1-r0", "apk", sourceName = "openssl", location = "/lib/apk/db/installed")
    private val libcrypto = SbomPackage("libcrypto3", "3.3.1-r0", "apk", sourceName = "openssl", location = "/lib/apk/db/installed")
    private val zlib = SbomPackage("zlib", "1.3.2-r0", "apk")

    private fun client(fake: FakeOsv, sleeps: MutableList<Long> = ArrayList()) = OsvClient(fake.baseUrl, sleep = { sleeps += it })

    @Test
    fun `maps packages to OSV ecosystems`() {
        fun mapped(pkg: SbomPackage, os: OsRelease?) = osvMapping(pkg, os)

        mapped(libssl, alpine) shouldBe OsvMapping.Mapped(OsvPackage("openssl", "Alpine:v3.20"), "3.3.1-r0")
        mapped(SbomPackage("libc6", "2.36-9", "deb", sourceName = "glibc", sourceVersion = "2.36-9+b1"), OsRelease("debian", "12")) shouldBe
            OsvMapping.Mapped(OsvPackage("glibc", "Debian:12"), "2.36-9+b1")
        mapped(SbomPackage("libc6", "2.39", "deb"), OsRelease("ubuntu", "24.04", "Ubuntu 24.04.1 LTS")) shouldBe
            OsvMapping.Mapped(OsvPackage("libc6", "Ubuntu:24.04:LTS"), "2.39")
        mapped(SbomPackage("libc6", "2.39", "deb"), OsRelease("ubuntu", "23.10")) shouldBe
            OsvMapping.Mapped(OsvPackage("libc6", "Ubuntu:23.10"), "2.39")
        mapped(SbomPackage("openssl-libs", "1:3.0.7-27.el9", "rpm", sourceName = "openssl"), OsRelease("rocky", "9.4")) shouldBe
            OsvMapping.Mapped(OsvPackage("openssl-libs", "Rocky Linux:9"), "1:3.0.7-27.el9")
        mapped(SbomPackage("bash", "5.1", "rpm"), OsRelease("rhel", "9.9")) shouldBe
            OsvMapping.Mapped(OsvPackage("bash", "Red Hat"), "5.1", "Red Hat:enterprise_linux:9:")
        mapped(SbomPackage("glibc", "2.40-r1", "apk"), OsRelease("wolfi", "20230201")) shouldBe
            OsvMapping.Mapped(OsvPackage("glibc", "Wolfi"), "2.40-r1")
        mapped(SbomPackage("stdlib", "go1.21.1", "golang"), null) shouldBe OsvMapping.Mapped(OsvPackage("stdlib", "Go"), "1.21.1")
        mapped(SbomPackage("jackson-databind", "2.15.0", "maven", namespace = "com.fasterxml.jackson.core"), null) shouldBe
            OsvMapping.Mapped(OsvPackage("com.fasterxml.jackson.core:jackson-databind", "Maven"), "2.15.0")
        mapped(SbomPackage("Requests_OAuthlib", "1.3.1", "pypi"), null) shouldBe
            OsvMapping.Mapped(OsvPackage("requests-oauthlib", "PyPI"), "1.3.1")
        mapped(SbomPackage("serde", "1.0.0", "cargo"), null) shouldBe OsvMapping.Mapped(OsvPackage("serde", "crates.io"), "1.0.0")
        // the distro of an attached SBOM's purl
        mapped(SbomPackage("musl", "1.2.5-r0", "apk", purl = "pkg:apk/alpine/musl@1.2.5-r0?os_name=alpine&os_version=3.21"), null) shouldBe
            OsvMapping.Mapped(OsvPackage("musl", "Alpine:v3.21"), "1.2.5-r0")

        (mapped(zlib, null) as OsvMapping.Unmapped).reason shouldContain "unknown distribution"
        (mapped(SbomPackage("x", "1", "generic"), null) as OsvMapping.Unmapped).reason shouldContain "unknown ecosystem"
        (mapped(SbomPackage("x", null, "npm"), null) as OsvMapping.Unmapped).reason shouldBe "no version"
        (mapped(SbomPackage("bash", "5", "rpm"), OsRelease("centos", "7")) as OsvMapping.Unmapped).reason shouldContain "centos"
        (mapped(SbomPackage("bash", "5", "deb"), alpine) as OsvMapping.Unmapped).reason shouldContain "apks"
        (mapped(SbomPackage("x", "1", "maven"), null) as OsvMapping.Unmapped).reason shouldContain "group id"
    }

    @Test
    fun `queries packages in one batch, one query per source package, and maps the results back`() {
        FakeOsv().use { fake ->
            fake.batch = { FakeOsv.resource("querybatch.json") }
            val packages = listOf(
                libssl,
                libcrypto,
                zlib,
                SbomPackage("golang.org/x/net", "v0.15.0", "golang", location = "/app/server"),
                SbomPackage("stdlib", "go1.21.1", "golang", location = "/app/server"),
                SbomPackage("mystery", "1.0", "generic"),
            )

            val report = client(fake).use { it.queryPackages(packages, alpine) }

            val queries = fake.batchRequests.single().queries()
            queries.map { it.getValue("package").jsonObject.getValue("name").jsonPrimitive.content } shouldContainExactly
                listOf("openssl", "zlib", "golang.org/x/net", "stdlib")
            queries[3]["version"] shouldBe JsonPrimitive("1.21.1")
            report.checked shouldBe 5
            report.skipped.single().pkg.name shouldBe "mystery"
            report.vulnerable.map { it.pkg.name } shouldContainExactly listOf("golang.org/x/net", "libcrypto3", "libssl3", "stdlib")
            report.vulnerable.single { it.pkg.name == "libssl3" }.vulnerabilityIds shouldContainExactly
                listOf("ALPINE-CVE-2024-6119", "ALPINE-CVE-2024-9143")
        }
    }

    @Test
    fun `chunks batch queries at 1000 and follows page tokens`() {
        FakeOsv().use { fake ->
            fake.batch = { body ->
                val results = body.queries().map { q ->
                    when {
                        q["page_token"] != null -> """{"vulns":[{"id":"GHSA-page-2"}]}"""

                        q.getValue("package").jsonObject["name"] == JsonPrimitive("pkg-0") ->
                            """{"vulns":[{"id":"GHSA-page-1"}],"next_page_token":"t1"}"""

                        else -> "{}"
                    }
                }
                """{"results":[${results.joinToString(",")}]}"""
            }
            val packages = (0 until 2500).map { SbomPackage("pkg-$it", "1.0.0", "npm") }

            val report = client(fake).use { it.queryPackages(packages) }

            fake.batchRequests.map { it.queries().size } shouldContainExactly listOf(1000, 1, 1000, 500)
            fake.batchRequests[1].queries().single()["page_token"] shouldBe JsonPrimitive("t1")
            report.vulnerable.single().vulnerabilityIds shouldContainExactly listOf("GHSA-page-1", "GHSA-page-2")
            report.checked shouldBe 2500
        }
    }

    @Test
    fun `checks a CVE through the distribution record derived from it`() {
        FakeOsv().use { fake ->
            fake.vulns["CVE-2024-6119"] = FakeOsv.resource("vulns-CVE-2024-6119.json")
            fake.vulns["ALPINE-CVE-2024-6119"] = FakeOsv.resource("vulns-ALPINE-CVE-2024-6119.json")
            fake.query = { FakeOsv.resource("query-openssl-alpine-3.20-3.3.1-r0.json") }

            val report = client(fake).use { it.checkCve("CVE-2024-6119", listOf(libssl, libcrypto, zlib), alpine) }

            fake.queryRequests.single().getValue("package").jsonObject["ecosystem"] shouldBe JsonPrimitive("Alpine:v3.20")
            report.notPresent.shouldBeFalse()
            report.candidates.map { it.pkg.name } shouldContainExactly listOf("libssl3", "libcrypto3")
            report.candidates.all { it.affected }.shouldBeTrue()
            report.candidates[0].matchedIds shouldContainExactly listOf("ALPINE-CVE-2024-6119")
            report.candidates[0].fixedVersions shouldContainExactly listOf("3.3.2-r0")
            report.message shouldContain "affected: libssl3 3.3.1-r0 (fixed in 3.3.2-r0)"
            fake.vulnFetches.keys shouldBe setOf("CVE-2024-6119", "ALPINE-CVE-2024-6119")
        }
    }

    @Test
    fun `a package at the fixed version is not affected`() {
        FakeOsv().use { fake ->
            fake.vulns["CVE-2024-6119"] = FakeOsv.resource("vulns-CVE-2024-6119.json")
            fake.vulns["ALPINE-CVE-2024-6119"] = FakeOsv.resource("vulns-ALPINE-CVE-2024-6119.json")
            val fixed = libssl.copy(version = "3.3.2-r0")

            val report = client(fake).use { it.checkCve("CVE-2024-6119", listOf(fixed), alpine) }

            val candidate = report.candidates.single()
            candidate.affected.shouldBeFalse()
            candidate.fixedVersions shouldContainExactly listOf("3.3.2-r0")
            report.message shouldContain "not affected"
        }
    }

    @Test
    fun `a CVE whose packages are not in the image is reported as not present`() {
        FakeOsv().use { fake ->
            fake.vulns["CVE-2024-6119"] = FakeOsv.resource("vulns-CVE-2024-6119.json")
            fake.vulns["DEBIAN-CVE-2024-6119"] = FakeOsv.resource("vulns-DEBIAN-CVE-2024-6119.json")

            val report = client(fake).use {
                it.checkCve("CVE-2024-6119", listOf(SbomPackage("zlib1g", "1.2.13", "deb", sourceName = "zlib")), OsRelease("debian", "12"))
            }

            report.notPresent.shouldBeTrue()
            report.candidates.shouldBeEmpty()
            report.affectedPackages shouldContainExactly listOf(OsvPackage("openssl", "Debian:12"))
            report.message shouldContain "not present in the image"
            fake.queryRequests.shouldBeEmpty()
        }
    }

    @Test
    fun `a CVE only Red Hat advisories link to by upstream is found by checking all packages`() {
        FakeOsv().use { fake ->
            fake.vulns["CVE-2024-6119"] = FakeOsv.resource("vulns-CVE-2024-6119.json")
            fake.vulns["RHSA-2024:6783"] = """
                {"id":"RHSA-2024:6783","upstream":["CVE-2024-6119","CVE-2024-5535"],"affected":[
                  {"package":{"name":"openssl-libs","ecosystem":"Red Hat:enterprise_linux:9::baseos"},
                   "ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"0"},{"fixed":"1:3.0.7-28.el9_4"}]}]}]}
            """.trimIndent()
            fake.vulns["RHSA-2024:9999"] = """{"id":"RHSA-2024:9999","upstream":["CVE-2024-0001"],"affected":[]}"""
            fake.batch = { body ->
                val results = body.queries().map { q ->
                    if (q.getValue("package").jsonObject["name"] == JsonPrimitive("openssl-libs")) {
                        """{"vulns":[{"id":"RHSA-2024:6783"},{"id":"RHSA-2024:9999"},{"id":"DEBIAN-CVE-2023-0001"}]}"""
                    } else {
                        "{}"
                    }
                }
                """{"results":[${results.joinToString(",")}]}"""
            }
            val packages = listOf(SbomPackage("openssl-libs", "1:3.0.7-27.el9", "rpm"), SbomPackage("bash", "5.1.8-9.el9", "rpm"))

            val report = client(fake).use { it.checkCve("CVE-2024-6119", packages, OsRelease("rhel", "9.4")) }

            val candidate = report.candidates.single()
            candidate.pkg.name shouldBe "openssl-libs"
            candidate.affected.shouldBeTrue()
            candidate.matchedIds shouldContainExactly listOf("RHSA-2024:6783")
            candidate.fixedVersions shouldContainExactly listOf("1:3.0.7-28.el9_4")
            // a record named after another CVE is not fetched
            fake.vulnFetches.keys shouldBe setOf("CVE-2024-6119", "RHSA-2024:6783", "RHSA-2024:9999")
        }
    }

    @Test
    fun `an unknown id fails with a clear message`() {
        FakeOsv().use { fake ->
            shouldThrow<OsvNotFoundException> { client(fake).use { it.checkCve("CVE-1999-0000", emptyList()) } }.message shouldBe
                "OSV has no vulnerability with the id 'CVE-1999-0000'"
        }
    }

    @Test
    fun `rate limiting is retried after Retry-After, then reported`() {
        FakeOsv().use { fake ->
            fake.vulns["GHSA-qppj-fm5r-hxr3"] = FakeOsv.resource("vulns-GHSA-qppj-fm5r-hxr3.json")
            val sleeps = ArrayList<Long>()
            fake.failures += listOf(429, 503)

            client(fake, sleeps).use { it.getVulnerability("GHSA-qppj-fm5r-hxr3").id shouldBe "GHSA-qppj-fm5r-hxr3" }
            sleeps shouldContainExactly listOf(2000L, 2000L)

            fake.failures += List(4) { 429 }
            shouldThrow<OsvException> { client(fake, sleeps).use { it.queryPackages(listOf(zlib), alpine) } }.message shouldContain
                "rate limited"
        }
    }

    @Test
    fun `a dropped connection is retried`() {
        FakeOsv().use { fake ->
            val sleeps = ArrayList<Long>()
            // the JDK retries a GET once itself, never a POST such as the batch query
            fake.failures += listOf(0, 0)
            client(fake, sleeps).use { it.queryPackages(listOf(zlib), alpine) }
            sleeps shouldContainExactly listOf(1000L, 2000L)

            fake.failures += List(4) { 0 }
            shouldThrow<OsvException> { client(fake, sleeps).use { it.queryPackages(listOf(zlib), alpine) } }.message shouldContain
                "OSV request POST /v1/querybatch failed"
        }
    }

    @Test
    fun `HTTP and network failures name the request`() {
        val fake = FakeOsv()
        fake.use {
            fake.failures += 500
            shouldThrow<OsvException> { client(fake).use { it.getVulnerability("X-1") } }.message shouldContain
                "HTTP 500 for GET /v1/vulns/X-1"
        }
        shouldThrow<OsvException> { client(fake).use { it.getVulnerability("X-1") } }.message shouldContain
            "OSV request GET /v1/vulns/X-1 failed"
    }
}
