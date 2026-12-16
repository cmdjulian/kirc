package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.ScanRequest
import de.cmdjulian.kirc.cli.service.ScanResult
import de.cmdjulian.kirc.cli.service.failingFindings
import de.cmdjulian.kirc.cli.service.osvBaseUrl
import de.cmdjulian.kirc.cli.service.scanImage
import de.cmdjulian.kirc.cli.supplychain.osv.FakeOsv
import de.cmdjulian.kirc.cli.supplychain.osv.OsvClient
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.queries
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@Timeout(120)
class ScanCommandTest {
    @TempDir
    lateinit var dir: Path

    private val image: String by lazy { "oci:${writeAlpineLayout(dir.resolve("alpine"))}" }

    /** OSV answering for the Alpine test image: openssl 3.3.1-r0 has two vulnerabilities, zlib none. */
    private fun fakeOsv(): FakeOsv = FakeOsv().apply {
        for (id in listOf("ALPINE-CVE-2024-6119", "ALPINE-CVE-2024-9143", "CVE-2024-6119")) vulns[id] = FakeOsv.resource("vulns-$id.json")
        batch = { body ->
            val results = body.queries().map { query ->
                if (query.getValue("package").jsonObject.getValue("name").jsonPrimitive.content == "openssl") {
                    """{"vulns":[{"id":"ALPINE-CVE-2024-6119"},{"id":"ALPINE-CVE-2024-9143"}]}"""
                } else {
                    "{}"
                }
            }
            """{"results":[${results.joinToString(",")}]}"""
        }
        query = { FakeOsv.resource("query-openssl-alpine-3.20-3.3.1-r0.json") }
    }

    private fun scan(osv: FakeOsv, vararg args: String): CommandRun = runKirc("scan", "--osv-url", osv.baseUrl.toString(), *args)

    @Test
    fun `lists the known vulnerabilities of the generated SBOM's packages, most severe first`() {
        fakeOsv().use { osv ->
            val run = scan(osv, "--plain", image)

            run.status shouldBe 0
            val out = run.out
            out shouldContain "source: generated ("
            out shouldContain ": 2 vulnerabilities ("
            out shouldContain "in 3 scanned packages (SBOM: generated)"
            out shouldContain "SEVERITY"
            out shouldContain "libssl3"
            out shouldContain "3.3.2-r0"
            osv.batchRequests.single().queries().map { it.getValue("package").jsonObject.getValue("ecosystem").jsonPrimitive.content }
                .distinct() shouldContainExactly listOf("Alpine:v3.20")
        }
    }

    @Test
    fun `--fail-on exits 1 for a finding at or above the severity and 0 below`() {
        fakeOsv().use { osv ->
            val failing = scan(osv, "--fail-on", "low", image)
            failing.status shouldBe 1
            failing.stderr shouldContain "FAIL: 1 vulnerabilities at or above low"

            scan(osv, "--fail-on", "critical", image).status shouldBe 0
        }
    }

    @Test
    fun `--json prints the report and filters apply`() {
        fakeOsv().use { osv ->
            val json = Json.parseToJsonElement(scan(osv, "--json", "--package", "zlib", image).out).jsonObject
            json.getValue("findings").jsonArray.shouldBeEmpty()
            json.getValue("filters").jsonObject.getValue("packageName").jsonPrimitive.content shouldBe "zlib"

            val fixable = Json.parseToJsonElement(scan(osv, "--json", "--fixable", "--severity", "medium", image).out).jsonObject
            fixable.getValue("source").jsonObject.getValue("kind").jsonPrimitive.content shouldBe "generated"
        }
    }

    @Test
    fun `--cve answers whether the image is affected, by which package and the fixed version`() {
        fakeOsv().use { osv ->
            val run = scan(osv, "--plain", "--cve", "CVE-2024-6119", image)

            run.status shouldBe 0
            run.out shouldContain "CVE-2024-6119: affected: libssl3 3.3.1-r0 (fixed in 3.3.2-r0)"
            run.out shouldContain "  libcrypto3 3.3.1-r0: affected (fixed in 3.3.2-r0)"

            val json = Json.parseToJsonElement(scan(osv, "--json", "--cve", "CVE-2024-6119", image).out).jsonObject
            json.getValue("affected").jsonPrimitive.content shouldBe "true"
            json.getValue("source").jsonObject.getValue("kind").jsonPrimitive.content shouldBe "generated"

            val rich = scan(osv, "--cve", "CVE-2024-6119", image).out
            rich shouldContain "✘ Affected"
            rich shouldContain "2 packages affected"
            rich shouldContain "Packages checked (2)"
            rich shouldContain "libcrypto3"
            rich shouldContain "https://osv.dev/vulnerability/CVE-2024-6119"
            rich shouldContain "https://nvd.nist.gov/vuln/detail/CVE-2024-6119"
            scan(osv, "--cve", "CVE-2024-6119", "--package", "zlib", image).out shouldContain "✔ Not affected"
        }
    }

    @Test
    fun `advisories link OSV, then GitHub for a GHSA id and NVD for a CVE id`() {
        advisoryUrls("GHSA-x527-x647-q7gg", listOf("CVE-2026-46595", "GO-2026-5023")) shouldContainExactly listOf(
            "https://osv.dev/vulnerability/GHSA-x527-x647-q7gg",
            "https://github.com/advisories/GHSA-x527-x647-q7gg",
            "https://nvd.nist.gov/vuln/detail/CVE-2026-46595",
        )
        advisoryUrls("ALPINE-CVE-2024-6119", emptyList()) shouldContainExactly listOf("https://osv.dev/vulnerability/ALPINE-CVE-2024-6119")
        osvUrl("GO-2024-1\u001b]8;;x") shouldBe "https://osv.dev/vulnerability/GO-2024-18x"
    }

    @Test
    fun `the rich view counts per severity and lists each finding with its summary under it`() {
        fakeOsv().use { osv ->
            val run = scan(osv, image)

            run.status shouldBe 0
            run.out shouldContain "Vulnerability scan"
            run.out shouldContain "2 vulnerabilities:"
            run.out shouldContain "Vulnerabilities (2)"
            run.out shouldContain "Severity"
            run.out shouldContain "libssl3"
            run.out shouldContain "3.3.2-r0"
            scan(osv, "--plain", "--json", image).status shouldBe 2
        }
    }

    @Test
    fun `--cve with --package narrows the check and an unknown id fails`() {
        fakeOsv().use { osv ->
            scan(osv, "--cve", "CVE-2024-6119", "--package", "zlib", image).out shouldContain "not present in the image"

            val unknown = scan(osv, "--cve", "CVE-1999-0001", image)
            unknown.status shouldBe 1
            unknown.stderr shouldContain "OSV has no vulnerability with the id 'CVE-1999-0001'"
            unknown.stderr shouldContain "hint: check the id"
        }
    }

    @Test
    fun `filters of a full scan and --fail-on are refused with --cve`() {
        fakeOsv().use { osv ->
            scan(osv, "--cve", "CVE-2024-6119", "--fail-on", "high", image).status shouldBe 2
            val severity = scan(osv, "--cve", "CVE-2024-6119", "--severity", "high", image)
            severity.status shouldBe 2
            severity.stderr shouldContain "do not apply to --cve"
            scan(osv, "--severity", "bad", image).stderr shouldContain "unknown severity 'bad'"
            osv.batchRequests.shouldBeEmpty()
        }
    }

    @Test
    fun `an unreachable OSV is an I-O error`() {
        val run = runKirc("scan", "--osv-url", "http://127.0.0.1:1", image)

        run.status shouldBe 1
        run.stderr shouldContain "OSV request POST /v1/querybatch failed"
    }

    @Test
    fun `the OSV URL must be http or https`() {
        osvBaseUrl(null) shouldBe OsvClient.DEFAULT_BASE_URL
        osvBaseUrl(" ") shouldBe OsvClient.DEFAULT_BASE_URL
        osvBaseUrl("http://osv.local:8080").toString() shouldBe "http://osv.local:8080"
        shouldThrow<InvalidRequestException> { osvBaseUrl("ftp://x") }
        shouldThrow<InvalidRequestException> { osvBaseUrl("http://bad host") }
    }

    @Test
    fun `the service returns the report, whose findings fail at a threshold`(): Unit = runBlocking {
        fakeOsv().use { osv ->
            val result = scanImage(ScanRequest(image, osvUrl = osv.baseUrl.toString())).shouldBeInstanceOf<ScanResult.Full>()

            result.platform shouldBe "linux/amd64"
            failingFindings(result.report, Severity.CRITICAL).map { it.id }.shouldBeEmpty()
            failingFindings(result.report, Severity.UNKNOWN).size shouldBe 2
            shouldThrow<InvalidRequestException> { scanImage(ScanRequest(image, cve = " ")) }
            shouldThrow<InvalidRequestException> { scanImage(ScanRequest(image, packageName = "")) }
            shouldThrow<InvalidRequestException> { scanImage(ScanRequest(image, cve = "CVE-1", fixableOnly = true)) }
        }
    }

    @Test
    fun `scan help documents --fail-on and hides the OSV URL`() {
        val help = runKirc("scan", "--help").out
        help shouldContain "--fail-on"
        help shouldNotContain "--osv-url"
    }
}
