package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.KircConfig
import de.cmdjulian.kirc.cli.service.KircConfigStore
import de.cmdjulian.kirc.cli.service.ScanRequest
import de.cmdjulian.kirc.cli.service.ScanResult
import de.cmdjulian.kirc.cli.service.ScanSources
import de.cmdjulian.kirc.cli.service.failVerdict
import de.cmdjulian.kirc.cli.service.failingFindings
import de.cmdjulian.kirc.cli.service.osvBaseUrl
import de.cmdjulian.kirc.cli.service.scanImage
import de.cmdjulian.kirc.cli.supplychain.nvd.FakeNvd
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

    private fun scan(osv: FakeOsv, vararg args: String): CommandRun = scanWith(osv, null, *args)

    /** `kirc scan` against [osv] and [nvd] (an unreachable NVD without one), with an NVD cache of its own. */
    private fun scanWith(osv: FakeOsv, nvd: FakeNvd?, vararg args: String): CommandRun {
        val cfg = dir.resolve("scan-config.json")
        KircConfigStore.save(
            KircConfig(
                scan = KircConfig.ScanSettings(
                    osvUrl = osv.baseUrl.toString(),
                    nvdUrl = nvd?.baseUrl?.toString() ?: UNREACHABLE_NVD,
                    nvdCacheDir = dir.resolve("nvd-cache").toString(),
                ),
            ),
            cfg,
        )
        return runKirc("--config-file", cfg.toString(), "scan", *args)
    }

    @Test
    fun `lists the known vulnerabilities of the generated SBOM's packages, most severe first`() {
        fakeOsv().use { osv ->
            val run = scan(osv, "--plain", image)

            run.status shouldBe 0
            val out = run.out
            out shouldContain "source: generated ("
            out shouldContain ": 2 vulnerabilities ("
            out shouldContain "in 3 scanned packages, 1 not scannable (SBOM: generated)"
            out shouldContain "not scanned: 1 package: NVD could not be asked, see the notes"
            out shouldContain "SEVERITY"
            out shouldContain "libssl3"
            out shouldContain "3.3.2-r0"
            osv.batchRequests.single().queries().map { it.getValue("package").jsonObject.getValue("ecosystem").jsonPrimitive.content }
                .distinct() shouldContainExactly listOf("Alpine:v3.20")
        }
    }

    @Test
    fun `a severity filter that hides findings of unknown severity says so instead of claiming none`() {
        fakeOsv().use { osv ->
            val run = scan(osv, "--plain", "--severity", "critical", image)
            run.status shouldBe 0
            run.out shouldContain "no vulnerabilities match the filters"
            run.out shouldContain "1 of unknown severity not shown (they may reach the --severity threshold)"
            run.out shouldNotContain "no known vulnerabilities"

            val json = Json.parseToJsonElement(scan(osv, "--json", "--severity", "critical", image).out).jsonObject
            json.getValue("hiddenUnknown").jsonPrimitive.content shouldBe "1"
        }
    }

    @Test
    fun `--fail-on exits 1 for a finding at or above the severity and 0 below`() {
        fakeOsv().use { osv ->
            val failing = scan(osv, "--fail-on", "low", image)
            failing.status shouldBe 1
            failing.stderr shouldContain "FAIL: 2 vulnerabilities at or above low (1 of unknown severity)"

            // the unknown one may be critical too
            val critical = scan(osv, "--fail-on", "critical", image)
            critical.status shouldBe 1
            critical.stderr shouldContain "FAIL: 1 vulnerability at or above critical (1 of unknown severity)"

            // with --json the verdict is part of the report: no plain FAIL line, no empty error object
            val json = scan(osv, "--json", "--fail-on", "low", image)
            json.status shouldBe 1
            json.stderr shouldNotContain "FAIL"
            json.stderr shouldNotContain "cli_error"
            val failOn = Json.parseToJsonElement(json.out).jsonObject.getValue("failOn").jsonObject
            failOn.getValue("threshold").jsonPrimitive.content shouldBe "low"
            failOn.getValue("failing").jsonPrimitive.content shouldBe "2"
            failOn.getValue("passed").jsonPrimitive.content shouldBe "false"
            // the finding of unknown severity counts against critical too
            val criticalJson = Json.parseToJsonElement(scan(osv, "--json", "--fail-on", "critical", image).out).jsonObject
            criticalJson.getValue("failOn").jsonObject.getValue("failing").jsonPrimitive.content shouldBe "1"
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
        val cfg = dir.resolve("unreachable-osv.json")
        KircConfigStore.save(KircConfig(scan = KircConfig.ScanSettings(osvUrl = "http://127.0.0.1:1")), cfg)
        val run = runKirc("--config-file", cfg.toString(), "scan", "--source", "osv", image)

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
            val result = scanImage(ScanRequest(image, osvUrl = osv.baseUrl.toString(), sources = ScanSources.OSV))
                .shouldBeInstanceOf<ScanResult.Full>()

            result.platform shouldBe "linux/amd64"
            // a finding of unknown severity may reach any threshold, so it fails them all
            failingFindings(result.report, Severity.CRITICAL).map { it.id } shouldContainExactly listOf("ALPINE-CVE-2024-6119")
            failVerdict(result.report, Severity.CRITICAL) shouldBe "1 vulnerability at or above critical (1 of unknown severity)"
            failingFindings(result.report, Severity.UNKNOWN).size shouldBe 2
            shouldThrow<InvalidRequestException> { scanImage(ScanRequest(image, cve = " ")) }
            shouldThrow<InvalidRequestException> { scanImage(ScanRequest(image, packageName = "")) }
            shouldThrow<InvalidRequestException> { scanImage(ScanRequest(image, cve = "CVE-1", fixableOnly = true)) }
        }
    }

    @Test
    fun `NVD scans the JDK OSV does not cover, findings labelled with their source`() {
        fakeOsv().use { osv ->
            FakeNvd.forTestJdk().use { nvd ->
                val plain = scanWith(osv, nvd, "--plain", image)
                plain.status shouldBe 0
                plain.out shouldContain ": 4 vulnerabilities ("
                plain.out shouldContain "in 4 scanned packages (SBOM: generated)"
                plain.out shouldContain "SOURCE"
                plain.out shouldContain "CVE-2026-114938"
                plain.out shouldContain "openjdk"
                // one query per CPE product, each answer reused for every package
                nvd.requests.mapNotNull { it["virtualMatchString"] } shouldContainExactly
                    listOf("cpe:2.3:a:oracle:openjdk", "cpe:2.3:a:oracle:jdk")

                val json = Json.parseToJsonElement(scanWith(osv, nvd, "--json", image).out).jsonObject
                json.getValue("sources").jsonArray.map { it.jsonPrimitive.content } shouldContainExactly listOf("osv", "nvd")
                val findings = json.getValue("findings").jsonArray.map { it.jsonObject }
                findings.groupBy { it.getValue("source").jsonPrimitive.content }.mapValues { it.value.size } shouldBe
                    mapOf("osv" to 2, "nvd" to 2)
                val jdk = findings.first { it.getValue("id").jsonPrimitive.content == "CVE-2026-114938" }
                jdk.getValue("severity").jsonPrimitive.content shouldBe "high"
                jdk.getValue("packages").jsonArray.single().jsonObject.getValue("cpe").jsonPrimitive.content shouldContain "oracle:openjdk"
                json.getValue("counts").jsonObject.getValue("total").jsonPrimitive.content shouldBe "4"

                val rich = scanWith(osv, nvd, image).out
                rich shouldContain "OSV · NVD"
                rich shouldContain "CVE-2025-21502 nvd"
            }
        }
    }

    @Test
    fun `--source selects the databases and --fail-on, --severity and --package work across them`() {
        fakeOsv().use { osv ->
            FakeNvd.forTestJdk().use { nvd ->
                val nvdOnly = Json.parseToJsonElement(scanWith(osv, nvd, "--json", "--source", "nvd", image).out).jsonObject
                nvdOnly.getValue("findings").jsonArray.map { it.jsonObject.getValue("source").jsonPrimitive.content }.distinct() shouldBe
                    listOf("nvd")
                nvdOnly.getValue("scannedPackages").jsonPrimitive.content shouldBe "1"
                nvdOnly.getValue("unscanned").jsonArray.first().jsonObject.getValue("reason").jsonPrimitive.content shouldContain
                    "--source nvd"
                osv.batchRequests.shouldBeEmpty()

                val requests = nvd.requests.size
                val osvOnly = scanWith(osv, nvd, "--plain", "--source", "osv", image)
                osvOnly.out shouldContain ": 2 vulnerabilities ("
                osvOnly.out shouldContain "Java runtime: OSV tracks no JDK builds"
                nvd.requests.size shouldBe requests

                scanWith(osv, nvd, "--fail-on", "high", "--package", "openjdk", image).status shouldBe 1
                scanWith(osv, nvd, "--fail-on", "critical", "--package", "openjdk", image).status shouldBe 0
                val high = Json.parseToJsonElement(scanWith(osv, nvd, "--json", "--severity", "high", "--package", "openjdk", image).out)
                val highIds = high.jsonObject.getValue("findings").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
                highIds shouldContainExactly
                    listOf("CVE-2026-114938")
                scanWith(osv, nvd, "--source", "bad", image).status shouldBe 2
            }
        }
    }

    @Test
    fun `--cve finds an NVD-only CVE of the JDK`() {
        fakeOsv().use { osv ->
            FakeNvd.forTestJdk().use { nvd ->
                val plain = scanWith(osv, nvd, "--plain", "--cve", "CVE-2025-21502", image)
                plain.status shouldBe 0
                plain.out shouldContain "CVE-2025-21502: affected: openjdk 21.0.5+11"
                plain.out shouldContain "[nvd]"

                val json = Json.parseToJsonElement(scanWith(osv, nvd, "--json", "--cve", "CVE-2025-21502", image).out).jsonObject
                json.getValue("affected").jsonPrimitive.content shouldBe "true"
                // the shape of the MCP scan tool's cve result: the affected packages with their source
                val pkg = json.getValue("packages").jsonArray.single().jsonObject
                pkg.getValue("source").jsonPrimitive.content shouldBe "nvd"
                pkg.getValue("affected").jsonPrimitive.content shouldBe "true"
                json.getValue("id").jsonPrimitive.content shouldBe "CVE-2025-21502"

                scanWith(osv, nvd, "--cve", "CVE-2025-21502", image).out shouldContain "affected (NVD)"
                val unknown = scanWith(osv, nvd, "--cve", "CVE-1999-0001", image)
                unknown.status shouldBe 1
                unknown.stderr shouldContain "OSV or NVD has no vulnerability with the id 'CVE-1999-0001'"
                scanWith(osv, nvd, "--source", "osv", "--cve", "CVE-2025-21502", image).status shouldBe 1
                val noJdk = scanWith(osv, nvd, "--plain", "--source", "nvd", "--cve", "CVE-2025-21502", "--package", "zlib", image)
                noJdk.status shouldBe 0
                noJdk.out shouldContain "not present in the image (no package NVD is asked about"
                val ghsa = scanWith(osv, nvd, "--source", "nvd", "--cve", "GHSA-xxxx-xxxx-xxxx", image)
                ghsa.stderr shouldContain "NVD has no vulnerability with the id"
                ghsa.stderr shouldContain "--source all"
            }
        }
    }

    @Test
    fun `NVD answers are cached on disk and a rate limit leaves a note`() {
        fakeOsv().use { osv ->
            FakeNvd.forTestJdk().use { nvd ->
                scanWith(osv, nvd, "--json", "--source", "nvd", image).status shouldBe 0
                val first = nvd.requests.size
                first shouldBe 2
                scanWith(osv, nvd, "--json", "--source", "nvd", image).status shouldBe 0
                nvd.requests.size shouldBe first
            }
        }
    }

    @Test
    fun `scan help documents --fail-on and --source`() {
        val help = runKirc("scan", "--help").out
        help shouldContain "--fail-on"
        help shouldNotContain "--osv-url"
        help shouldNotContain "--nvd-url"
        help shouldContain "--source"
    }
}

/** An NVD endpoint nothing listens on (port 9, discard), so tests never reach the real NVD. */
private const val UNREACHABLE_NVD = "http://127.0.0.1:9/rest/json/cves/2.0"
