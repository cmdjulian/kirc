package de.cmdjulian.kirc.cli.supplychain.nvd

import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.PackageTypes
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import de.cmdjulian.kirc.cli.supplychain.sbom.javaCpes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class NvdTest {
    @TempDir
    lateinit var dir: Path

    private val jdk = SbomPackage(
        name = "openjdk",
        version = "21.0.5+11",
        type = PackageTypes.JDK,
        location = "/opt/java/openjdk",
        cpes = javaCpes("21.0.5+11", jre = false),
    )

    private fun cve(vararg matches: String, metrics: String = ""): NvdCve = NvdJson.decodeFromString(
        NvdCve.serializer(),
        """{"id":"CVE-2099-0001","descriptions":[{"lang":"de","value":"x"},{"lang":"en","value":"Line one\nline two"}],
            |"metrics":{$metrics},"configurations":[{"nodes":[{"operator":"OR","negate":false,"cpeMatch":[${matches.joinToString(",")}]}]}]}
        """.trimMargin(),
    )

    private fun match(criteria: String, vararg range: Pair<String, String>, vulnerable: Boolean = true): String =
        """{"vulnerable":$vulnerable,"criteria":"$criteria"${range.joinToString("") { (k, v) -> ",\"$k\":\"$v\"" }}}"""

    private val oracleJdk = Cpe.parse("cpe:2.3:a:oracle:jdk:21.0.5:*:*:*:*:*:*:*")!!

    @Test
    fun `parses CPE 2-3 names`() {
        val cpe = Cpe.parse("cpe:2.3:a:oracle:jdk:1.8.0:update411:*:*:enterprise_performance_pack:*:*:*")!!
        cpe.productKey shouldBe "a:oracle:jdk"
        cpe.productMatchString shouldBe "cpe:2.3:a:oracle:jdk"
        cpe.version shouldBe "1.8.0"
        cpe.update shouldBe "update411"
        cpe.swEdition shouldBe "enterprise_performance_pack"
        Cpe.parse("cpe:2.3:a:vendor:pro\\:duct:1.0")!!.product shouldBe "pro\\:duct"
        Cpe.parse("cpe:2.3:a:oracle:jdk")!!.version shouldBe "*"
        Cpe.parse("cpe:/a:oracle:jdk:1.8").shouldBeNull()
        Cpe.parse("pkg:generic/openjdk").shouldBeNull()
        Cpe.parse("cpe:2.3:a::jdk").shouldBeNull()
    }

    @Test
    fun `matches version ranges and reports the first fixed version`() {
        val inRange = cve(match("cpe:2.3:a:oracle:jdk:*:*:*:*:*:*:*:*", "versionStartIncluding" to "21", "versionEndExcluding" to "21.0.6"))
        matchCve(inRange, oracleJdk, "21.0.5+11") shouldBe CpeMatchResult("cpe:2.3:a:oracle:jdk:*:*:*:*:*:*:*:*", "21.0.6")
        matchCve(inRange, oracleJdk, "21.0.6+7").shouldBeNull()
        matchCve(inRange, oracleJdk, "17.0.12").shouldBeNull()

        val excluding =
            cve(match("cpe:2.3:a:oracle:jdk:*:*:*:*:*:*:*:*", "versionStartExcluding" to "21.0.5", "versionEndIncluding" to "21.0.8"))
        matchCve(excluding, oracleJdk, "21.0.5").shouldBeNull()
        matchCve(excluding, oracleJdk, "21.0.8").shouldNotBeNull().fixedIn.shouldBeNull()

        val other =
            cve(
                match("cpe:2.3:a:oracle:graalvm_for_jdk:21.0.5:*:*:*:*:*:*:*"),
                match("cpe:2.3:a:oracle:jdk:*:*:*:*:*:*:*:*", vulnerable = false),
            )
        matchCve(other, oracleJdk, "21.0.5").shouldBeNull()
        matchCve(cve(match("cpe:2.3:a:oracle:jdk:*:*:*:*:*:*:*:*")), oracleJdk, "1").shouldNotBeNull()
        matchCve(cve(match("cpe:2.3:a:oracle:jdk:-:*:*:*:*:*:*:*")), oracleJdk, "21.0.5").shouldBeNull()
        val rejected = cve(match("cpe:2.3:a:oracle:jdk:*:*:*:*:*:*:*:*")).copy(vulnStatus = "Rejected")
        matchCve(rejected, oracleJdk, "21.0.5").shouldBeNull()
    }

    @Test
    fun `an exact Oracle version is the last affected release of its feature release`() {
        val cpu = cve(
            match("cpe:2.3:a:oracle:jdk:1.8.0:update411:*:*:-:*:*:*"),
            match("cpe:2.3:a:oracle:jdk:1.8.0:update421:*:*:enterprise_performance_pack:*:*:*"),
            match("cpe:2.3:a:oracle:jdk:17.0.11:*:*:*:*:*:*:*"),
            match("cpe:2.3:a:oracle:jdk:21.0.3:*:*:*:*:*:*:*"),
        )
        matchCve(cpu, oracleJdk, "21.0.3+9").shouldNotBeNull()
        matchCve(cpu, oracleJdk, "21.0.1").shouldNotBeNull()
        matchCve(cpu, oracleJdk, "21.0.4+7").shouldBeNull()
        matchCve(cpu, oracleJdk, "17.0.11").shouldNotBeNull()
        matchCve(cpu, oracleJdk, "11.0.2").shouldBeNull()
        val java8 = Cpe.parse("cpe:2.3:a:oracle:jdk:1.8.0:update412:*:*:*:*:*:*")!!
        matchCve(cpu, java8, "1.8.0_412").shouldBeNull() // the 421 criterion is the Enterprise Performance Pack only
        matchCve(cpu, java8, "1.8.0_402").shouldNotBeNull()
        matchCve(cve(match("cpe:2.3:a:oracle:jre:1.7.0:*:*:*:*:*:*:*")), Cpe.parse("cpe:2.3:a:oracle:jre:1.7.0:update80")!!, "1.7.0_80")
            .shouldNotBeNull()

        // other products compare exactly
        val zlib = Cpe.parse("cpe:2.3:a:zlib:zlib:1.3:*:*:*:*:*:*:*")!!
        matchCve(cve(match("cpe:2.3:a:zlib:zlib:1.3:*:*:*:*:*:*:*")), zlib, "1.3").shouldNotBeNull()
        matchCve(cve(match("cpe:2.3:a:zlib:zlib:1.3:*:*:*:*:*:*:*")), zlib, "1.2.13").shouldBeNull()
        VersionScheme.Generic.compare("1.2.10", null, "1.2.9", null) shouldBe 1
        VersionScheme.Generic.compare("1.2", null, "1.2.1", null) shouldBe -1
        VersionScheme.Generic.compare("1.2b", null, "1.2a", null) shouldBe 1
        VersionScheme.Generic.compare("1.2.1", null, "1.2.a", null) shouldBe 1
        VersionScheme.Generic.matchesExact("1.3", "p1", "1.3", "p2").shouldBeFalse()
        VersionScheme.Generic.matchesExact("1.3", "p1", "1.3", "*").shouldBeTrue()
    }

    @Test
    fun `rates CVSS v3-1 before v4-0 and v2, NVD's own rating first`() {
        val v31 = """"cvssMetricV31":[{"type":"Secondary","cvssData":{"baseScore":5.0,"baseSeverity":"MEDIUM","vectorString":"CVSS:3.1/x"}},
            |{"type":"Primary","cvssData":{"baseScore":8.1,"baseSeverity":"HIGH","vectorString":"CVSS:3.1/y"}}]
        """.trimMargin()
        rateNvdSeverity(cve(metrics = v31)).let {
            it.severity shouldBe Severity.HIGH
            it.score shouldBe 8.1
            it.vector shouldBe "CVSS:3.1/y"
        }
        rateNvdSeverity(cve(metrics = """"cvssMetricV40":[{"cvssData":{"baseScore":9.3,"baseSeverity":"CRITICAL"}}]""")).severity shouldBe
            Severity.CRITICAL
        rateNvdSeverity(cve(metrics = """"cvssMetricV2":[{"cvssData":{"baseScore":5.0},"baseSeverity":"MEDIUM"}]""")).severity shouldBe
            Severity.MEDIUM
        rateNvdSeverity(cve(metrics = """"cvssMetricV30":[{"cvssData":{"baseScore":7.5}}]""")).severity shouldBe Severity.HIGH
        rateNvdSeverity(cve()).severity shouldBe Severity.UNKNOWN
    }

    @Test
    fun `parses real NVD answers`() {
        val page = NvdJson.decodeFromString(NvdResponse.serializer(), FakeNvd.resource("cves-oracle-openjdk.json"))
        page.totalResults shouldBe 2
        val record = page.vulnerabilities.last().cve
        record.id shouldBe "CVE-2026-114938"
        record.description!! shouldContain "Oracle Java SE"
        rateNvdSeverity(record).severity shouldBe Severity.HIGH
        val openjdk = Cpe.parse(jdk.cpes.first())!!
        matchCve(record, openjdk, "21.0.5+11").shouldNotBeNull().criteria shouldContain "oracle:openjdk"
        matchCve(page.vulnerabilities.first().cve, openjdk, "21.0.5+11").shouldBeNull()
        matchCve(page.vulnerabilities.first().cve, openjdk, "21.0.1").shouldNotBeNull().fixedIn shouldBe "21.0.2"
    }

    @Test
    fun `only JDK packages with a CPE that OSV does not cover are asked about`() {
        isNvdPackage(jdk, null).shouldBeTrue()
        isNvdPackage(jdk.copy(cpes = emptyList()), null).shouldBeFalse()
        isNvdPackage(jdk.copy(version = null), null).shouldBeFalse()
        isNvdPackage(SbomPackage("zlib", "1.3", PackageTypes.GENERIC, cpes = listOf("cpe:2.3:a:zlib:zlib:1.3")), null).shouldBeFalse()
        isNvdPackage(jdk.copy(type = PackageTypes.APK), OsRelease("alpine", "3.20")).shouldBeFalse()
    }

    @Test
    fun `the client sends the API key, pages through results and answers CVE ids`() {
        FakeNvd().use { fake ->
            val first = FakeNvd.resource("cves-oracle-jdk.json").replace("\"totalResults\": 2", "\"totalResults\": 3")
            fake.products["cpe:2.3:a:oracle:jdk"] = first
            NvdClient(fake.baseUrl, apiKey = "secret").use { client ->
                client.hasApiKey.shouldBeTrue()
                // the fake answers the same page again, so the third CVE is a repeat and the loop ends after it
                client.cvesFor("cpe:2.3:a:oracle:jdk").size shouldBe 4
                fake.requests.map { it["startIndex"] } shouldContainExactly listOf("0", "2")
                fake.requests.first().keys shouldContainExactlyInAnyOrder
                    listOf("virtualMatchString", "noRejected", "resultsPerPage", "startIndex")
                fake.apiKeys.distinct() shouldContainExactly listOf("secret")
                client.cve("cve-2099-1").shouldBeNull()
                fake.requests.last()["cveId"] shouldBe "CVE-2099-1"
            }
        }
    }

    @Test
    fun `rate limiting is retried with a backoff, then reported`() {
        FakeNvd.forTestJdk().use { fake ->
            val slept = ArrayList<Long>()
            NvdClient(fake.baseUrl, sleep = { slept += it }).use { client ->
                fake.failures += listOf(403, 503)
                client.cvesFor("cpe:2.3:a:oracle:jdk").size shouldBe 2
                slept shouldContainExactly listOf(6_000L, 12_000L)

                fake.failures += listOf(429, 429, 429)
                val e = shouldThrow<NvdRateLimitedException> { client.cvesFor("cpe:2.3:a:oracle:jdk") }
                e.message!! shouldContain "HTTP 429"
                e.message!! shouldContain "kirc system config set scan.nvdApiKey <KEY>"

                fake.failures += 400
                shouldThrow<NvdException> { client.cve("CVE-2025-21502") }.message!! shouldContain "HTTP 400"

                // a dropped connection is retried after a second, not NVD's rate-limit backoff (the JDK retries a GET
                // once itself, so the second drop reaches the client)
                slept.clear()
                fake.failures += listOf(0, 0)
                client.cvesFor("cpe:2.3:a:oracle:jdk").size shouldBe 2
                slept shouldContain 1_000L
            }
            NvdClient(fake.baseUrl.resolve("/nothing-here"), maxAttempts = 1).use { client ->
                shouldThrow<NvdException> { client.cve("CVE-2025-21502") }.message!! shouldContain "HTTP 404"
            }
        }
        NvdClient(java.net.URI.create("http://127.0.0.1:9/x")).use { client ->
            shouldThrow<NvdException> { client.cve("CVE-2025-21502") }.message!! shouldContain "failed"
        }
    }

    @Test
    fun `keeps at most five requests per 30 seconds without a key`() {
        var now = 0L
        val slept = ArrayList<Long>()
        val limiter = RateLimiter(5, 30_000, { now }, {
            slept += it
            now += it
        })
        repeat(5) { limiter.acquire() }
        slept.shouldBeEmpty()
        now = 1_000
        limiter.acquire()
        slept shouldContainExactly listOf(29_000L)
    }

    @Test
    fun `caches answers on disk for a day and ignores broken entries`() {
        FakeNvd.forTestJdk().use { fake ->
            var now = System.currentTimeMillis()
            val cacheDir = dir.resolve("cache")
            val cache = NvdCache(cacheDir, Duration.ofHours(24)) { now }
            NvdClient(fake.baseUrl, cache = cache).use { it.cvesFor("cpe:2.3:a:oracle:jdk") }
            NvdClient(fake.baseUrl, cache = cache).use { it.cvesFor("cpe:2.3:a:oracle:jdk").size shouldBe 2 }
            fake.requests.size shouldBe 1

            now += Duration.ofHours(25).toMillis()
            NvdClient(fake.baseUrl, cache = cache).use { it.cvesFor("cpe:2.3:a:oracle:jdk") }
            fake.requests.size shouldBe 2

            Files.list(cacheDir).use { files -> files.forEach { Files.write(it, "broken".toByteArray()) } }
            now = System.currentTimeMillis()
            NvdClient(fake.baseUrl, cache = cache).use { it.cvesFor("cpe:2.3:a:oracle:jdk").size shouldBe 2 }
            fake.requests.size shouldBe 3

            // a cache directory that cannot be created is no error
            val blocked = dir.resolve("file")
            Files.writeString(blocked, "x")
            NvdClient(fake.baseUrl, cache = NvdCache(blocked.resolve("sub"))).use { it.cvesFor("cpe:2.3:a:oracle:jdk").size shouldBe 2 }
        }
        NvdCache.defaultDir(mapOf("XDG_CACHE_HOME" to "/c"), "/u") shouldBe Path.of("/c/kirc/nvd")
        NvdCache.defaultDir(mapOf("HOME" to "/h"), "/u", "Linux") shouldBe Path.of("/h/.cache/kirc/nvd")
        NvdCache.defaultDir(emptyMap(), "/u", "Linux") shouldBe Path.of("/u/.cache/kirc/nvd")
        NvdCache.defaultDir(emptyMap(), null, "Linux").shouldBeNull()
    }

    @Test
    fun `scanNvd queries each product once, merges matches per CVE and notes failures`() {
        FakeNvd.forTestJdk().use { fake ->
            val steps = ArrayList<String>()
            val progress = object : OperationProgress {
                override fun step(text: String) {
                    steps += text
                }
            }
            val second = jdk.copy(location = "/opt/other")
            val result = NvdClient(fake.baseUrl).use { scanNvd(it, listOf(jdk, second), progress) }

            steps shouldContainExactly listOf("Querying NVD for 2 packages")
            fake.requests.size shouldBe 2
            result.scanned shouldBe 2
            result.findings.map { it.id } shouldContainExactlyInAnyOrder listOf("CVE-2025-21502", "CVE-2026-114938")
            result.findings.forEach { it.source shouldBe "nvd" }
            result.findings.first { it.id == "CVE-2025-21502" }.packages.map { it.location } shouldContainExactly
                listOf("/opt/java/openjdk", "/opt/other")

            fake.failures += listOf(500)
            val partial = NvdClient(fake.baseUrl, maxAttempts = 1).use { scanNvd(it, listOf(jdk)) }
            partial.notes.single() shouldContain "NVD was not asked about a:oracle:openjdk"
            partial.findings.map { it.id } shouldContainExactly listOf("CVE-2025-21502")
            partial.failed.shouldBeEmpty()

            NvdClient(fake.baseUrl).use { scanNvd(it, emptyList()).scanned shouldBe 0 }
        }
        val unreachable = NvdClient(java.net.URI.create("http://127.0.0.1:9/x")).use { scanNvd(it, listOf(jdk)) }
        unreachable.scanned shouldBe 0
        unreachable.failed shouldContainExactly listOf(jdk)
    }

    @Test
    fun `checkNvdCve names the packages of the products the CVE lists`() {
        FakeNvd.forTestJdk().use { fake ->
            NvdClient(fake.baseUrl).use { client ->
                val check = checkNvdCve(client, "CVE-2025-21502", listOf(jdk, jdk.copy(version = "21.0.6+7")))
                check.record.shouldNotBeNull()
                check.products shouldContainExactlyInAnyOrder listOf("oracle:jdk", "oracle:jre")
                check.candidates.map { it.affected } shouldContainExactly listOf(true, false)
                check.candidates.first().source shouldBe "nvd"
                checkNvdCve(client, "CVE-2099-0001", listOf(jdk)).record.shouldBeNull()
            }
        }
    }
}
