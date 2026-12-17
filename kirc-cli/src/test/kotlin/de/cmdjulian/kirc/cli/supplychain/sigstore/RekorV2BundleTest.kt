package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.CHAINGUARD_IDENTITY
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.GITHUB_ISSUER
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.withServed
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * The Sigstore bundles chainguard attaches as referrers ([SigstoreFixture.CHAINGUARD_BUNDLES]): DSSE envelopes logged in
 * Rekor v2 as `hashedrekord` 0.0.2 entries, whose digest is of the DSSE pre-authentication encoding, not the payload.
 */
class RekorV2BundleTest {
    private val fixture = SigstoreFixture.CHAINGUARD_BUNDLES
    private val policy = VerificationPolicy(identity = CHAINGUARD_IDENTITY, issuer = GITHUB_ISSUER)

    private fun bundleBlob(blob: String): ByteArray = fixture.blobs.getValue(blob)

    private fun verifyBundle(blob: ByteArray): SignatureReport =
        verifyMaterial(bundleMaterial(blob, "bundle"), fixture.digest, policy, TrustedRoot.embedded())

    private fun json(blob: ByteArray): JsonObject = Json.parseToJsonElement(blob.decodeToString()).jsonObject

    /** [bundle] with the transparency log entry of [donor]: a real, logged entry of another signature. */
    private fun withEntryOf(bundle: ByteArray, donor: ByteArray): ByteArray {
        val target = json(bundle)
        val material = target.getValue("verificationMaterial").jsonObject
        val entries = json(donor).getValue("verificationMaterial").jsonObject.getValue("tlogEntries")
        val replaced = JsonObject(material + ("tlogEntries" to entries))
        return JsonObject(target + ("verificationMaterial" to replaced)).toString().encodeToByteArray()
    }

    @Test
    fun `the signature and the three attestation bundles verify`() {
        val report = withServed(fixture) { client, repository -> verifyImage(client, repository, fixture.digest, policy) }

        report.status shouldBe VerificationStatus.VERIFIED_IDENTITY
        report.signatures shouldHaveSize 1
        report.attestations.map { it.predicateType } shouldContainExactlyInAnyOrder listOf(
            "https://slsa.dev/provenance/v1",
            "https://apko.dev/image-configuration",
            "https://spdx.dev/Document",
        )
        report.entries.forEach { entry ->
            entry.reason.shouldBeNull()
            entry.verified shouldBe true
            entry.source shouldBe SignatureSource.REFERRER_BUNDLE
            entry.identity shouldBe CHAINGUARD_IDENTITY
            // Rekor v2 records no integration time: the signing time is the RFC 3161 timestamp's
            entry.integratedTime.shouldBeNull()
        }
        val signature = report.signatures.single()
        signature.tlogIndex shouldBe 261497516
        signature.timestamp shouldBe "2026-12-17T00:05:31Z"
        signature.artifact shouldBe "sha256:27aa4ba77b4a85c8ba83f0b1fa091d4b0b201c0c7bd70090120519399d6415b2"
        report.attestations.mapNotNull { it.tlogIndex } shouldContainExactlyInAnyOrder listOf(252929194L, 252929196L, 252929199L)
    }

    @Test
    fun `the cosign tags and the bundles of the same image all verify`() {
        val both = SigstoreFixture.CHAINGUARD_WITH_BUNDLES
        val report = withServed(both) { client, repository -> verifyImage(client, repository, both.digest, policy) }

        report.signatures.map { it.source } shouldContainExactlyInAnyOrder
            listOf(SignatureSource.COSIGN_TAG, SignatureSource.REFERRER_BUNDLE)
        report.attestations shouldHaveSize 6
        report.entries.filterNot { it.verified }.map { it.reason } shouldBe emptyList()
    }

    @Test
    fun `the log entry of another signature does not verify`() {
        val signature = bundleBlob(SIGNATURE)
        val provenance = bundleBlob(PROVENANCE)

        // the entry and its inclusion proof are valid, but they log the provenance statement's signature
        verifyBundle(withEntryOf(signature, provenance)).reason shouldBe
            "transparency log entry does not match the signature: artifact digest differs"
        verifyBundle(withEntryOf(provenance, bundleBlob(SPDX))).reason shouldBe
            "transparency log entry does not match the signature: artifact digest differs"
    }

    @Test
    fun `a changed statement does not verify`() {
        val bundle = json(bundleBlob(PROVENANCE))
        val envelope = bundle.getValue("dsseEnvelope").jsonObject
        val payload = Base64.getDecoder().decode((envelope.getValue("payload") as JsonPrimitive).content).decodeToString()
        val forged = payload.replace("terraform-provider-apko", "terraform-provider-apk0")
        val tampered = JsonObject(
            bundle + (
                "dsseEnvelope" to JsonObject(
                    envelope + ("payload" to JsonPrimitive(Base64.getEncoder().encodeToString(forged.encodeToByteArray()))),
                )
                ),
        )

        verifyBundle(tampered.toString().encodeToByteArray()).reason shouldBe "signature does not verify with the certificate's key"
    }

    @Test
    fun `the entry body records the digest of the pre-authentication encoding, not of the payload`() {
        val material = bundleMaterial(bundleBlob(SPDX), "bundle")
        val content = material.content as SignedContent.Envelope
        val signature = content.envelope.signatures.single().signature
        val expected = ExpectedEntry(content, signature, material.certificate, material.certificate!!.publicKey)
        val entry = material.tlogEntries.single()
        val body = json(Base64.getDecoder().decode(entry.body))

        checkEntryBody(body, expected).shouldBeNull()
        val payloadDigest = sha256(content.envelope.payload)
        val asPayloadDigest = body.toString().replace(
            Base64.getEncoder().encodeToString(sha256(content.envelope.pae())),
            Base64.getEncoder().encodeToString(payloadDigest),
        )
        checkEntryBody(json(asPayloadDigest.encodeToByteArray()), expected) shouldBe "artifact digest differs"
        // as a Rekor v1 hashedrekord, a DSSE envelope is not accepted at all
        val v1 = body.toString().replace("\"apiVersion\":\"0.0.2\"", "\"apiVersion\":\"0.0.1\"")
        checkEntryBody(json(v1.encodeToByteArray()), expected) shouldBe "a DSSE envelope is not logged as a hashedrekord 0.0.1 entry"
    }

    private companion object {
        /** The blobs of the bundles: the cosign signature statement, the SLSA provenance and the SPDX SBOM. */
        const val SIGNATURE = "2f68f7d9dc57fda20237f57b37fd8cc6fe231e98477cfb83e6951f9715630044"
        const val PROVENANCE = "a8435e1a4f7c04c0a07efe0679159a17276d960bb4a89685f1927d75b1bb6104"
        const val SPDX = "fba687c5cf8d4968a45aa16b06b3fa841bea95550d0d271ed55d25259dbbc49a"
    }
}
