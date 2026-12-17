package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.ProvenanceSummary
import de.cmdjulian.kirc.cli.service.SbomResult
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomDocument
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/** An SBOM or provenance read from an attestation whose signature does not verify is flagged in every output. */
class AttestationVerificationViewTest {
    private val warning = "the signature of this attestation does not verify (x): its content is not vouched for"
    private val unverified = ScanSource.attached("cosign attestation sha256:abc, NOT verified, spdx-2.3", "unverified", warning)
    private val verified = ScanSource.attached("cosign attestation sha256:abc, verified, spdx-2.3", "verified")

    private fun result(source: ScanSource) = SbomResult("img", "linux/amd64", SbomDocument("spdx-2.3", "x", emptyList()), source)

    private fun provenance(verification: String, warning: String? = null) = ProvenanceSummary(
        image = "img",
        platform = "linux/amd64",
        origin = "cosign-attestation",
        source = "cosign attestation sha256:abc",
        predicateType = "https://slsa.dev/provenance/v1",
        verification = verification,
        warning = warning,
    )

    @Test
    fun `the SBOM source says when its signature does not verify`() {
        sourceText(unverified) shouldContain "attached, signature NOT verified"
        sourceText(verified) shouldNotContain "NOT verified"
        describe(unverified) shouldContain "\nwarning: $warning"
        describe(verified) shouldNotContain "warning"
        val source = sbomJson(result(unverified)).getValue("source").jsonObject
        source.getValue("verification").jsonPrimitive.content shouldBe "unverified"
        source.getValue("warning").jsonPrimitive.content shouldBe warning
        sbomJson(result(verified)).getValue("source").jsonObject.containsKey("warning") shouldBe false
    }

    @Test
    fun `the provenance view names the signature state and warns when it does not verify`() {
        provenanceLines(provenance("verified")) shouldContain "signature:    verified"
        provenanceLines(provenance("verified")).none { it.startsWith("warning:") } shouldBe true
        provenanceLines(provenance("unverified", warning)) shouldContain "warning: $warning"
        provenanceLines(provenance("")).map { it.substringBefore(':') } shouldNotContain "signature"
    }
}
