package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.withServed
import de.cmdjulian.kirc.cli.supplychain.sigstore.SyntheticSigstore.base64
import de.cmdjulian.kirc.cli.supplychain.sigstore.SyntheticSigstore.pem
import de.cmdjulian.kirc.cli.supplychain.sigstore.SyntheticSigstore.sign
import de.cmdjulian.kirc.cli.supplychain.sigstore.SyntheticSigstore.simpleSigning
import de.cmdjulian.kirc.cli.supplychain.sigstore.SyntheticSigstore.statement
import de.cmdjulian.kirc.model.Digest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.security.KeyPair

/** Key-based signatures: the cosign v2.4.1 fixture (P-256 key, no transparency log) and JDK-made signatures. */
class KeyBasedVerificationTest {
    private val fixture = SigstoreFixture.COSIGN_KEY
    private val key = loadPublicKey(fixture.text("cosign.pub"))
    private val digest = Digest.of("synthetic image".encodeToByteArray())

    private fun payloadMaterial(keys: KeyPair, payload: ByteArray = simpleSigning(digest), entries: List<TlogEntry> = emptyList()) =
        SignatureMaterial(
            SignatureKind.SIGNATURE,
            SignatureSource.COSIGN_TAG,
            "sha256:test",
            SignedContent.Payload(payload, sign(keys.private, payload)),
            null,
            entries,
            emptyList(),
            null,
        )

    private fun envelopeMaterial(keys: KeyPair, entries: (DsseEnvelope) -> List<TlogEntry> = { emptyList() }): SignatureMaterial {
        val unsigned = DsseEnvelope("application/vnd.in-toto+json", statement(digest), emptyList())
        val envelope = DsseEnvelope(unsigned.payloadType, unsigned.payload, listOf(DsseSignature(sign(keys.private, unsigned.pae()), null)))
        return SignatureMaterial(
            SignatureKind.ATTESTATION,
            SignatureSource.REFERRER_BUNDLE,
            "sha256:test",
            SignedContent.Envelope(envelope),
            null,
            entries(envelope),
            emptyList(),
            "https://slsa.dev/provenance/v1",
        )
    }

    @Test
    fun `a cosign key signature and attestation verify with the public key`() {
        val report = withServed(fixture) { client, repository ->
            verifyImage(client, repository, fixture.digest, VerificationPolicy(publicKey = key, requireTransparencyLog = false))
        }

        report.verified shouldBe true
        report.entries.all { it.verified } shouldBe true
        report.entries.first().keyFingerprint shouldBe "sha256:d6e3615c5561f91c3ca41e6ec36484865120f8ea01bda562b24ca1fd63ee22ca"
        report.entries.first().identity.shouldBeNull()
        report.status shouldBe VerificationStatus.VERIFIED_IDENTITY
        report.summary shouldBe
            "verified-identity: signed with key sha256:d6e3615c5561f91c3ca41e6ec36484865120f8ea01bda562b24ca1fd63ee22ca; " +
            "attestations: https://slsa.dev/provenance/v1 verified"
        val provenance = report.verifiedStatements("https://slsa.dev/provenance/v1").single()
        provenance["predicate"]!!.jsonObject["buildDefinition"]!!.jsonObject["buildType"]!!.jsonPrimitive.content shouldBe
            "https://example.com/kirc-test@v1"
    }

    @Test
    fun `a key signature without transparency log entry fails by default`() {
        val report =
            withServed(fixture) { client, repository ->
                verifyImage(client, repository, fixture.digest, VerificationPolicy(publicKey = key))
            }

        report.verified shouldBe false
        report.entries.first().reason shouldBe "no transparency log entry"
    }

    @Test
    fun `a wrong key does not verify`() {
        val other = SyntheticSigstore.ecKey().public
        val report = withServed(fixture) { client, repository ->
            verifyImage(client, repository, fixture.digest, VerificationPolicy(publicKey = other, requireTransparencyLog = false))
        }

        report.verified shouldBe false
        report.entries.first().reason shouldBe "signature does not verify with the public key"
        report.entries.first().keyFingerprint shouldBe fingerprint(other)
    }

    @Test
    fun `without a key, key signatures are reported as needing one`() {
        val report = withServed(fixture) { client, repository -> verifyImage(client, repository, fixture.digest, VerificationPolicy()) }

        report.entries.first().reason shouldBe "signed with a key: pass its public key to verify"
    }

    @Test
    fun `a keyless signature does not verify with a key`() {
        val chainguard = SigstoreFixture.CHAINGUARD
        val report =
            withServed(chainguard) { client, repository ->
                verifyImage(client, repository, chainguard.digest, VerificationPolicy(publicKey = key))
            }

        report.verified shouldBe false
        report.entries.first().reason shouldBe "signature does not verify with the public key"
    }

    @Test
    fun `ECDSA P-256 and P-384, RSA and Ed25519 signatures verify`() {
        val keyPairs =
            listOf(
                SyntheticSigstore.ecKey(),
                SyntheticSigstore.ecKey("secp384r1"),
                SyntheticSigstore.rsaKey(),
                SyntheticSigstore.ed25519Key(),
            )
        keyPairs.forEach { keys ->
            val policy = VerificationPolicy(publicKey = loadPublicKey(pem(keys.public)), requireTransparencyLog = false)

            verifyMaterial(payloadMaterial(keys), digest, policy, TrustedRoot.embedded()).verified shouldBe true
            verifyMaterial(envelopeMaterial(keys), digest, policy, TrustedRoot.embedded()).verified shouldBe true
        }
    }

    @Test
    fun `a payload without an image digest is not verified`() {
        val keys = SyntheticSigstore.ecKey()
        val policy = VerificationPolicy(publicKey = keys.public, requireTransparencyLog = false)

        val root = TrustedRoot.embedded()
        verifyMaterial(payloadMaterial(keys, """{"critical":{}}""".encodeToByteArray()), digest, policy, root).reason shouldBe
            "simple signing payload names no image digest"
        verifyMaterial(payloadMaterial(keys, "not json".encodeToByteArray()), digest, policy, root).reason!! shouldStartWith
            "malformed simple signing payload"
    }

    @Test
    fun `a SET-backed hashedrekord entry verifies and reports its index and time`() {
        val keys = SyntheticSigstore.ecKey()
        val log = SyntheticSigstore.Log(SyntheticSigstore.ecKey())
        val payload = simpleSigning(digest)
        val signature = sign(keys.private, payload)
        val body =
            """{"apiVersion":"0.0.1","kind":"hashedrekord",""" +
                """"spec":{"data":{"hash":{"algorithm":"sha256","value":"${sha256(payload).toHexString()}"}},""" +
                """"signature":{"content":"${base64(signature)}","publicKey":{"content":"${base64(pem(keys.public).encodeToByteArray())}"}}}}"""
        val material = SignatureMaterial(
            SignatureKind.SIGNATURE,
            SignatureSource.COSIGN_TAG,
            "sha256:test",
            SignedContent.Payload(payload, signature),
            null,
            listOf(log.promise(body)),
            emptyList(),
            null,
        )

        val report = verifyMaterial(material, digest, VerificationPolicy(publicKey = keys.public), log.trustedRoot())

        report.verified shouldBe true
        report.tlogIndex shouldBe 42
        report.integratedTime shouldBe "2027-01-15T08:00:00Z"
        val expired = log.trustedRoot(end = "2026-01-01T00:00:00Z")
        verifyMaterial(material, digest, VerificationPolicy(publicKey = keys.public), expired).reason shouldBe
            "transparency log key is not valid at the integration time 2027-01-15T08:00:00Z"
    }

    @Test
    fun `a Rekor v2 style entry with an Ed25519 checkpoint verifies through its inclusion proof`() {
        val keys = SyntheticSigstore.ecKey()
        val log = SyntheticSigstore.Log(SyntheticSigstore.ed25519Key())
        val material = envelopeMaterial(keys) { envelope ->
            val body =
                """{"apiVersion":"0.0.2","kind":"dsse","spec":{"dsseV002":{"payloadHash":{"algorithm":"SHA2_256","digest":"${base64(
                    sha256(envelope.payload),
                )}"},""" +
                    """"signatures":[{"content":"${base64(envelope.signatures.single().signature)}","verifier":{"publicKey":{"rawBytes":"${base64(
                        keys.public.encoded,
                    )}"}}}]}}}"""
            listOf(log.included(body))
        }

        val report = verifyMaterial(material, digest, VerificationPolicy(publicKey = keys.public), log.trustedRoot())

        report.verified shouldBe true
        report.tlogIndex shouldBe 1002
        report.integratedTime.shouldBeNull()
        report.statement!!["predicateType"]!!.jsonPrimitive.content shouldBe "https://slsa.dev/provenance/v1"
    }

    @Test
    fun `a checkpoint signed by another key does not verify`() {
        val keys = SyntheticSigstore.ecKey()
        val log = SyntheticSigstore.Log(SyntheticSigstore.ed25519Key())
        val payload = simpleSigning(digest)
        val signature = sign(keys.private, payload)
        val body =
            """{"apiVersion":"0.0.2","kind":"hashedrekord","spec":{"hashedRekordV002":{"data":{"algorithm":"SHA2_256","digest":"${base64(
                sha256(payload),
            )}"},""" +
                """"signature":{"content":"${base64(signature)}","verifier":{"publicKey":{"rawBytes":"${base64(keys.public.encoded)}"}}}}}}"""
        val entry = { signer: KeyPair -> log.included(body, index = 0, others = 6, checkpointSigner = signer.private) }
        val material = { tlog: TlogEntry ->
            SignatureMaterial(
                SignatureKind.SIGNATURE,
                SignatureSource.REFERRER_BUNDLE,
                "x",
                SignedContent.Payload(payload, signature),
                null,
                listOf(tlog),
                emptyList(),
                null,
            )
        }
        val policy = VerificationPolicy(publicKey = keys.public)

        verifyMaterial(material(entry(log.key)), digest, policy, log.trustedRoot()).verified shouldBe true
        verifyMaterial(material(entry(SyntheticSigstore.ed25519Key())), digest, policy, log.trustedRoot()).reason shouldBe
            "checkpoint is not signed by the transparency log"
    }

    @Test
    fun `an intoto entry records the doubly encoded envelope signature`() {
        val keys = SyntheticSigstore.ecKey()
        val log = SyntheticSigstore.Log(SyntheticSigstore.ecKey())
        val material = envelopeMaterial(keys) { envelope ->
            val sig = base64(base64(envelope.signatures.single().signature).encodeToByteArray())
            val body =
                """{"apiVersion":"0.0.2","kind":"intoto","spec":{"content":{"envelope":{"payloadType":"application/vnd.in-toto+json",""" +
                    """"signatures":[{"sig":"$sig","publicKey":"${base64(pem(keys.public).encodeToByteArray())}"}]},""" +
                    """"payloadHash":{"algorithm":"sha256","value":"${sha256(envelope.payload).toHexString()}"}}}}"""
            listOf(log.promise(body))
        }

        verifyMaterial(material, digest, VerificationPolicy(publicKey = keys.public), log.trustedRoot()).verified shouldBe true
    }

    @Test
    fun `an entry recording another verifier does not verify`() {
        val keys = SyntheticSigstore.ecKey()
        val log = SyntheticSigstore.Log(SyntheticSigstore.ecKey())
        val material = envelopeMaterial(keys) { envelope ->
            val body =
                """{"apiVersion":"0.0.1","kind":"dsse",""" +
                    """"spec":{"payloadHash":{"algorithm":"sha256","value":"${sha256(envelope.payload).toHexString()}"},""" +
                    """"signatures":[{"signature":"${base64(envelope.signatures.single().signature)}",""" +
                    """"verifier":"${base64(pem(SyntheticSigstore.ecKey().public).encodeToByteArray())}"}]}}"""
            listOf(log.promise(body))
        }

        verifyMaterial(material, digest, VerificationPolicy(publicKey = keys.public), log.trustedRoot()).reason shouldBe
            "transparency log entry does not match the signature: signature or verifier differs"
    }

    @Test
    fun `loadPublicKey reads public keys and certificates and rejects anything else`() {
        loadPublicKey(pem(SyntheticSigstore.rsaKey().public)).algorithm shouldBe "RSA"
        loadPublicKey(pem(SyntheticSigstore.ed25519Key().public)).algorithm shouldBe "EdDSA"
        loadPublicKey(pem(SyntheticSigstore.ecKey("secp384r1").public)).algorithm shouldBe "EC"
        val certificate = SigstoreFixture.CHAINGUARD.let { it.layer(it.cosignTag(".sig"), 0).annotations.getValue(Cosign.CERTIFICATE) }
        loadPublicKey(certificate).algorithm shouldBe "EC"

        shouldThrow<IllegalArgumentException> { loadPublicKey("not a key") }.message shouldBe "no PEM block found; expected a PUBLIC KEY"
        shouldThrow<IllegalArgumentException> {
            loadPublicKey("-----BEGIN RSA PUBLIC KEY-----\nAAAA\n-----END RSA PUBLIC KEY-----")
        }.message!! shouldContain
            "unsupported PEM block RSA PUBLIC KEY"
        shouldThrow<IllegalArgumentException> {
            loadPublicKey("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----")
        }.message!! shouldStartWith
            "malformed public key"
    }
}
