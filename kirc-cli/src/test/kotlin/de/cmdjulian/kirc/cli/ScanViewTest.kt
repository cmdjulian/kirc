package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.ScanResult
import de.cmdjulian.kirc.cli.supplychain.osv.AffectedPackage
import de.cmdjulian.kirc.cli.supplychain.osv.ScanReport
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.SeverityCounts
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilityFinding
import de.cmdjulian.kirc.cli.supplychain.osv.VulnerabilitySources
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/** The findings table of `scan`: a Summary column instead of a line under each finding. */
class ScanViewTest {
    private fun pkg(name: String, version: String, vararg fixed: String) =
        AffectedPackage(name, version, "Go", fixedVersions = fixed.toList())

    private val findings = listOf(
        VulnerabilityFinding(
            "GHSA-x527-x647-q7gg",
            severity = Severity.CRITICAL,
            score = 10.0,
            summary = "golang.org/x/crypto: Invoking VerifiedPublicKeyCallback permissions skip enforcement",
            packages = listOf(pkg("golang.org/x/crypto", "v0.24.0", "0.52.0")),
        ),
        VulnerabilityFinding(
            "GHSA-2v4p-qf9q-27wj",
            severity = Severity.HIGH,
            summary = "gRPC-Go xDS servers: Denial of Service (DoS) via crash due to missing `:authority` and a long rest of " +
                "the summary that does not fit two lines of the column at all, not even close to it",
            packages = listOf(
                pkg("google.golang.org/grpc", "v1.59.0", "1.82.2", "1.83.2", "1.84.0-dev.0.20260825144003-d5a41119e0e3"),
                pkg("google.golang.org/grpc/other", "v1.59.0"),
            ),
        ),
        VulnerabilityFinding(
            "CVE-2026-1",
            severity = Severity.UNKNOWN,
            packages = listOf(pkg("openjdk", "21.0.1")),
            source = VulnerabilitySources.NVD,
        ),
    )

    private val result = ScanResult.Full(
        "mopy:v1.2.0",
        "linux/amd64",
        ScanReport(
            ScanSource.attached("BuildKit attestation"),
            counts = SeverityCounts(critical = 1, high = 1, unknown = 1, total = 3),
            findings = findings,
            scannedPackages = 4,
            unscannedPackages = 0,
        ),
    )

    private fun render(width: Int) = renderScan(result, ReportView(testTerminal(width)))

    private fun rowsOf(text: String) = text.substringAfter("══ Vulnerabilities").lines().drop(3).filter { it.isNotBlank() }

    @Test
    fun `the summary is the last column, without the package name in front and cut after two lines`() {
        val text = render(160)
        text shouldContain Regex("""Severity +ID +Score +Package +Installed +Fixed in +Summary""")
        val rows = rowsOf(text)
        rows[0] shouldContain
            Regex("""CRITICAL +GHSA-x527-x647-q7gg +10\.0 +golang\.org/x/crypto +v0\.24\.0 +0\.52\.0 +Invoking VerifiedPublicKeyCallback""")
        rows.none { it.trimStart().startsWith("golang.org/x/crypto:") } shouldBe true
        text shouldContain "…"
        // the second package of a finding has no summary of its own
        rows.single { "grpc/other" in it } shouldNotContain "gRPC"
        text shouldContain Regex("""CVE-2026-1 nvd +openjdk +21\.0\.1 +-""")
        text.lines().filter { it.length > 160 } shouldBe emptyList()
    }

    @Test
    fun `a terminal too narrow for a readable summary leaves the column out and says where to find it`() {
        val text = render(80)
        text shouldNotContain "Summary"
        text shouldContain "summaries left out at this width: widen the terminal, or --plain/--json"
        text.lines().filter { it.length > 80 } shouldBe emptyList()
        render(120) shouldContain "Summary"
    }

    @Test
    fun `a summary loses a leading package name only when a separator follows it`() {
        summaryText("golang.org/x/crypto: Invoking it", "golang.org/x/crypto") shouldBe "Invoking it"
        summaryText("golang.org/x/crypto vulnerable to x", "golang.org/x/crypto") shouldBe "Vulnerable to x"
        summaryText("golang.org/x/cryptography is fine", "golang.org/x/crypto") shouldBe "golang.org/x/cryptography is fine"
        summaryText("golang.org/x/crypto", "golang.org/x/crypto") shouldBe "golang.org/x/crypto"
        summaryText("golang.org/x/crypto:", "golang.org/x/crypto") shouldBe "golang.org/x/crypto:"
        summaryText(null, "x") shouldBe ""
        summaryText("  ", "x") shouldBe ""
    }
}
