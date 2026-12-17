package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.CHAINGUARD_IDENTITY
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.GITHUB_ISSUER
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.withServed
import de.cmdjulian.kirc.model.Digest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Base64

/** Keyless (Fulcio + Rekor) cosign signatures and attestations of cgr.dev/chainguard/static, served by a fake registry. */
class KeylessVerificationTest {
    private val policy = VerificationPolicy(identity = CHAINGUARD_IDENTITY, issuer = GITHUB_ISSUER)

    private fun verify(
        fixture: SigstoreFixture,
        policy: VerificationPolicy,
        digest: Digest = fixture.digest,
        root: TrustedRoot = TrustedRoot.embedded(),
    ) = withServed(fixture) { client, repository -> verifyImage(client, repository, digest, policy, root) }

    @Test
    fun `a keyless signature and its attestations verify against identity and issuer`() {
        val report = verify(SigstoreFixture.CHAINGUARD, policy)

        report.verified shouldBe true
        report.status shouldBe VerificationStatus.VERIFIED_IDENTITY
        report.identityPinned shouldBe true
        report.reason.shouldBeNull()
        report.summary shouldBe "verified-identity: signed by $CHAINGUARD_IDENTITY via $GITHUB_ISSUER, in Rekor at index 4429293047 " +
            "(2026-12-16T01:30:54Z); attestations: https://slsa.dev/provenance/v1 verified, " +
            "https://apko.dev/image-configuration verified, " +
            "https://spdx.dev/Document verified"
        report.signatures shouldHaveSize 1
        report.attestations shouldHaveSize 3
        val signature = report.signatures.single()
        signature.source shouldBe SignatureSource.COSIGN_TAG
        signature.identity shouldBe CHAINGUARD_IDENTITY
        signature.issuer shouldBe GITHUB_ISSUER
        signature.tlogIndex shouldBe 4429293047
        signature.integratedTime shouldBe "2026-12-16T01:30:54Z"
        signature.statement.shouldBeNull()
        signature.workflow shouldBe WorkflowInfo(
            repository = "https://github.com/chainguard-images/images",
            ref = "refs/heads/main",
            sha = "c34a855e8f3e9a942daad3f0bca075f283015e2b",
            trigger = "push",
            workflow = CHAINGUARD_IDENTITY,
            run = "https://github.com/chainguard-images/images/actions/runs/49691749509/attempts/1",
        )
        report.entries.map { it.predicateType } shouldContainExactly
            listOf(null, "https://slsa.dev/provenance/v1", "https://apko.dev/image-configuration", "https://spdx.dev/Document")
    }

    @Test
    fun `verified attestations expose their in-toto statements by predicate type`() {
        val report = verify(SigstoreFixture.CHAINGUARD, policy)

        report.verifiedStatements() shouldHaveSize 3
        val provenance = report.verifiedStatements("https://slsa.dev/provenance/v1").single()
        provenance["predicateType"]?.jsonPrimitive?.content shouldBe "https://slsa.dev/provenance/v1"
        val subject = (provenance["subject"] as JsonArray).first().jsonObject
        subject["digest"]!!.jsonObject["sha256"]!!.jsonPrimitive.content shouldBe SigstoreFixture.CHAINGUARD.digest.hex
        report.verifiedStatements("https://example.com/none") shouldBe emptyList()
    }

    @Test
    fun `the report serializes to compact JSON without empty fields`() {
        val report = verify(SigstoreFixture.CHAINGUARD, policy)
        val json = Json.parseToJsonElement(report.toJson()).jsonObject

        json["verified"] shouldBe JsonPrimitive(true)
        json["status"] shouldBe JsonPrimitive("verified-identity")
        json.containsKey("reason") shouldBe false
        val first = (json["signatures"] as JsonArray).first().jsonObject
        first["source"] shouldBe JsonPrimitive("cosign-tag")
        first.containsKey("reason") shouldBe false
        (first["workflow"] as JsonObject)["trigger"] shouldBe JsonPrimitive("push")
        (json["attestations"] as JsonArray).first().jsonObject.containsKey("statement") shouldBe false
        val full = Json.parseToJsonElement(report.toJson(includeStatements = true)).jsonObject
        ((full["attestations"] as JsonArray).first().jsonObject["statement"] as JsonObject)["_type"].shouldNotBeNull()
    }

    @Test
    fun `a regex identity policy matches like cosign`() {
        val regex =
            VerificationPolicy(identityRegex = Regex("^https://github.com/chainguard-images/"), issuerRegex = Regex("githubusercontent"))

        verify(SigstoreFixture.CHAINGUARD, regex).verified shouldBe true
    }

    @Test
    fun `a wrong identity is reported with the actual signer`() {
        val report =
            verify(
                SigstoreFixture.CHAINGUARD,
                policy.copy(identity = "https://github.com/evil/repo/.github/workflows/release.yaml@refs/heads/main"),
            )

        report.verified shouldBe false
        report.status shouldBe VerificationStatus.SIGNED_UNVERIFIED
        report.reason shouldBe "signed by $CHAINGUARD_IDENTITY (issuer $GITHUB_ISSUER), not the expected identity and issuer"
        report.entries.none { it.verified } shouldBe true
        report.entries.first().reason shouldBe
            "signed by $CHAINGUARD_IDENTITY (issuer $GITHUB_ISSUER), not the expected identity and issuer"
        report.entries.first().identity shouldBe CHAINGUARD_IDENTITY
        report.verifiedStatements() shouldBe emptyList()
        report.summary shouldStartWith "signed-unverified: 1 signatures, none verified: signed by"
    }

    @Test
    fun `a wrong issuer is not verified`() {
        val report = verify(SigstoreFixture.CHAINGUARD, policy.copy(issuer = "https://accounts.google.com"))

        report.verified shouldBe false
        report.entries.first().reason!! shouldContain "not the expected identity and issuer"
    }

    @Test
    fun `a non-matching identity regex is not verified`() {
        val report =
            verify(
                SigstoreFixture.CHAINGUARD,
                VerificationPolicy(identityRegex = Regex("^https://github.com/sigstore/"), issuer = GITHUB_ISSUER),
            )

        report.verified shouldBe false
    }

    @Test
    fun `discovery verifies keyless signatures cryptographically and says the identity is not pinned`() {
        val report = verify(SigstoreFixture.CHAINGUARD, VerificationPolicy.discover())

        report.verified shouldBe true
        report.status shouldBe VerificationStatus.VERIFIED
        report.identityPinned shouldBe false
        report.summary shouldStartWith "verified: signed by $CHAINGUARD_IDENTITY via $GITHUB_ISSUER, in Rekor at index 4429293047 " +
            "(2026-12-16T01:30:54Z); identity not pinned"
        val signature = report.signatures.single()
        signature.verified shouldBe true
        signature.identity shouldBe CHAINGUARD_IDENTITY
        signature.issuer shouldBe GITHUB_ISSUER
        signature.tlogIndex shouldBe 4429293047
        report.attestations.all { it.verified } shouldBe true
        report.verifiedStatements("https://spdx.dev/Document") shouldHaveSize 1
    }

    @Test
    fun `discovery still rejects what is cryptographically broken`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".sig")
        val bundle = fixture.layer(tag, 0).annotations.getValue(Cosign.BUNDLE)
        fixture.setLayerAnnotation(tag, 0, Cosign.BUNDLE, bundle.replace("\"integratedTime\":1797384654", "\"integratedTime\":1797384700"))

        val report = verify(fixture, VerificationPolicy.discover())

        report.status shouldBe VerificationStatus.SIGNED_UNVERIFIED
        report.reason shouldBe "invalid signed entry timestamp of transparency log entry 4429293047"
        report.summary shouldStartWith "signed-unverified: 1 signatures, none verified: invalid signed entry timestamp"
        report.signatures.single().identity shouldBe CHAINGUARD_IDENTITY
    }

    @Test
    fun `keyless pinning needs both an identity and an issuer, and excludes a key`() {
        shouldThrow<IllegalArgumentException> { VerificationPolicy(identity = CHAINGUARD_IDENTITY) }.message shouldBe
            "keyless verification needs both an identity and an issuer (exact or regex)"
        shouldThrow<IllegalArgumentException> { VerificationPolicy(issuerRegex = Regex("x")) }
        shouldThrow<IllegalArgumentException> {
            VerificationPolicy(publicKey = SyntheticSigstore.ecKey().public, identity = "a", issuer = "b")
        }.message shouldBe "a public key cannot be combined with an identity or issuer"
        VerificationPolicy.discover().isPinned shouldBe false
        policy.isPinned shouldBe true
    }

    @Test
    fun `a tampered payload does not verify`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".sig")
        val payload =
            fixture.layerBlob(tag, 0).decodeToString().replace("cosign container image signature", "cosign container image signaturE")
        fixture.replaceLayerBlob(tag, 0, payload.encodeToByteArray())

        val report = verify(fixture, policy)

        report.verified shouldBe false
        report.entries.first().reason shouldBe "signature does not verify with the certificate's key"
    }

    @Test
    fun `a signature of another digest does not verify for this one`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val other = Digest.of("another image".encodeToByteArray())
        fixture.manifests["sha256-${other.hex}.sig"] = fixture.manifests.getValue(fixture.cosignTag(".sig"))
        fixture.manifests["sha256-${other.hex}.att"] = fixture.manifests.getValue(fixture.cosignTag(".att"))

        val report = verify(fixture, policy, other)

        report.verified shouldBe false
        report.entries.first().reason shouldBe "signature is for ${fixture.digest}, not $other"
        report.entries[1].reason shouldBe "in-toto subject ${fixture.digest} is not $other"
    }

    @Test
    fun `a tampered signed entry timestamp does not verify`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".sig")
        val bundle = fixture.layer(tag, 0).annotations.getValue(Cosign.BUNDLE)
        val set = Json.parseToJsonElement(bundle).jsonObject["SignedEntryTimestamp"]!!.jsonPrimitive.content
        val tampered = Base64.getDecoder().decode(set).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        fixture.setLayerAnnotation(tag, 0, Cosign.BUNDLE, bundle.replace(set, Base64.getEncoder().encodeToString(tampered)))

        val report = verify(fixture, policy)

        report.verified shouldBe false
        report.entries.first().reason shouldBe "invalid signed entry timestamp of transparency log entry 4429293047"
    }

    @Test
    fun `a tampered integration time breaks the signed entry timestamp`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".sig")
        val bundle = fixture.layer(tag, 0).annotations.getValue(Cosign.BUNDLE)
        fixture.setLayerAnnotation(tag, 0, Cosign.BUNDLE, bundle.replace("\"integratedTime\":1797384654", "\"integratedTime\":1797384700"))

        verify(fixture, policy).entries.first().reason shouldBe "invalid signed entry timestamp of transparency log entry 4429293047"
    }

    @Test
    fun `a log entry of another signature does not verify`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".sig")
        // the SET of the first attestation is valid, but its body records the attestation, not this signature
        val attestationBundle = fixture.layer(fixture.cosignTag(".att"), 0).annotations.getValue(Cosign.BUNDLE)
        fixture.setLayerAnnotation(tag, 0, Cosign.BUNDLE, attestationBundle)

        verify(fixture, policy).entries.first().reason shouldBe
            "transparency log entry does not match the signature: a dsse entry records a DSSE envelope, not this signature"
    }

    @Test
    fun `the log entry of another attestation does not verify`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".att")
        // a valid dsse entry with a valid SET, but of the first attestation's payload
        fixture.setLayerAnnotation(tag, 1, Cosign.BUNDLE, fixture.layer(tag, 0).annotations.getValue(Cosign.BUNDLE))

        val reasons = verify(fixture, policy).attestations.map { it.reason }

        reasons.count { it == null } shouldBe 2
        reasons shouldContain "transparency log entry does not match the signature: payload digest differs"
    }

    @Test
    fun `a missing transparency log entry fails unless allowed, and keyless then has no signing time`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".sig")
        fixture.setLayerAnnotation(tag, 0, Cosign.BUNDLE, "")

        verify(fixture, policy).entries.first().reason shouldBe "no transparency log entry"
        verify(fixture, policy.copy(requireTransparencyLog = false)).entries.first().reason shouldBe
            "no verified signing time (transparency log integration time or RFC 3161 timestamp)"
    }

    @Test
    fun `the certificate must be valid at the integration time`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val leaf = parseCertificates(fixture.layer(fixture.cosignTag(".sig"), 0).annotations.getValue(Cosign.CERTIFICATE)).single()
        val integrated = Instant.parse("2026-12-16T01:30:54Z")

        verifyFulcioCertificate(leaf, TrustedRoot.embedded(), integrated)
        val error = shouldThrow<SigstoreException> { verifyFulcioCertificate(leaf, TrustedRoot.embedded(), integrated.plusSeconds(3600)) }
        error.message shouldBe
            "certificate (valid 2026-12-16T01:30:53Z to 2026-12-16T01:40:53Z) was not valid at the signing time 2026-12-16T02:30:54Z"
    }

    @Test
    fun `a certificate without the code signing usage is no signing certificate`() {
        val root = TrustedRoot.embedded()
        // a Fulcio CA certificate chains to the trusted root but carries no code signing extended key usage
        val ca = root.certificateAuthorities.last().root

        val error = shouldThrow<SigstoreException> { verifyFulcioCertificate(ca, root, Instant.parse("2026-12-16T01:30:54Z")) }

        error.message shouldBe "certificate is not a code signing certificate"
    }

    @Test
    fun `a certificate authority outside its validity window is not trusted`() {
        val embedded = String(TrustedRoot::class.java.getResourceAsStream(TrustedRoot.EMBEDDED_RESOURCE)!!.readAllBytes())
        // end the current Fulcio CA's window before the signing time
        val root =
            TrustedRoot.parse(
                embedded.replace(
                    "\"start\": \"2022-04-13T20:06:15Z\"",
                    "\"start\": \"2022-04-13T20:06:15Z\", \"end\": \"2023-01-01T00:00:00Z\"",
                ),
            )

        val report = verify(SigstoreFixture.CHAINGUARD, policy, root = root)

        report.entries.first().reason shouldBe "no trusted certificate authority is valid at the signing time 2026-12-16T01:30:54Z"
    }

    @Test
    fun `a certificate that does not chain to the trusted root is not verified`() {
        val embedded = String(TrustedRoot::class.java.getResourceAsStream(TrustedRoot.EMBEDDED_RESOURCE)!!.readAllBytes())
        val json = Json.parseToJsonElement(embedded).jsonObject
        // only the 2021 CA, its window stretched over the signing time
        val authorities = (json["certificateAuthorities"] as JsonArray).first().jsonObject
        val oldCa = JsonObject(authorities + ("validFor" to JsonObject(mapOf("start" to JsonPrimitive("2021-01-01T00:00:00Z")))))
        val root = TrustedRoot.parse(JsonObject(json + ("certificateAuthorities" to JsonArray(listOf(oldCa)))).toString())

        verify(SigstoreFixture.CHAINGUARD, policy, root = root).entries.first().reason shouldBe
            "certificate does not chain to a trusted Fulcio root"
    }

    @Test
    fun `a log unknown to the trusted root is not trusted`() {
        val embedded = String(TrustedRoot::class.java.getResourceAsStream(TrustedRoot.EMBEDDED_RESOURCE)!!.readAllBytes())
        val json = Json.parseToJsonElement(embedded).jsonObject
        val root = TrustedRoot.parse(JsonObject(json + ("tlogs" to JsonArray(emptyList()))).toString())

        verify(SigstoreFixture.CHAINGUARD, policy, root = root).entries.first().reason shouldBe
            "transparency log c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d is not in the trusted root"
    }
}
