package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.service.registryClient
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.CHAINGUARD_IDENTITY
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.GITHUB_ISSUER
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.withServed
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.security.Signature

/** Discovery: unknown and broken formats are reported, never thrown; missing tags are no error. */
class DiscoveryTest {
    private val policy = VerificationPolicy(identity = CHAINGUARD_IDENTITY, issuer = GITHUB_ISSUER)

    private fun verify(fixture: SigstoreFixture) =
        withServed(fixture) { client, repository -> verifyImage(client, repository, fixture.digest, policy) }

    @Test
    fun `an image without signatures reports none`() {
        val fixture = SigstoreFixture.CHAINGUARD
        fixture.manifests.clear()
        fixture.manifests["unrelated"] = SigstoreFixture.CHAINGUARD.manifests.getValue(fixture.cosignTag(".sig"))

        val report = verify(fixture)

        report.verified shouldBe false
        report.status shouldBe VerificationStatus.UNSIGNED
        report.entries shouldBe emptyList()
        report.summary shouldStartWith "unsigned: no signatures found for "
        Json.parseToJsonElement(report.toJson()).jsonObject.keys shouldBe setOf("image", "status", "verified", "identityPinned", "summary")
    }

    @Test
    fun `attestations alone leave an image unsigned but are listed`() {
        val fixture = SigstoreFixture.CHAINGUARD
        fixture.manifests.remove(fixture.cosignTag(".sig"))

        val report = verify(fixture)

        report.status shouldBe VerificationStatus.UNSIGNED
        report.attestations shouldHaveSize 3
        report.summary shouldBe
            "unsigned: no signatures found for ${report.image}; attestations: https://slsa.dev/provenance/v1 verified, " +
            "https://apko.dev/image-configuration verified, https://spdx.dev/Document verified"
    }

    @Test
    fun `an attestation moved under the signature tag is still an attestation, not a signature`() {
        val fixture = SigstoreFixture.CHAINGUARD
        // someone with write access copies the (validly signed) attestations into the .sig tag of an unsigned image
        fixture.manifests[fixture.cosignTag(".sig")] = fixture.manifests.getValue(fixture.cosignTag(".att"))
        fixture.manifests.remove(fixture.cosignTag(".att"))

        val report = verify(fixture)

        report.verified shouldBe false
        report.status shouldBe VerificationStatus.UNSIGNED
        report.signatures shouldBe emptyList()
        report.attestations shouldHaveSize 3
    }

    @Test
    fun `the suspending variant verifies on the blocking client`() {
        val fixture = SigstoreFixture.CHAINGUARD
        MiniRegistry().use { registry ->
            registryClient(CredentialProvider.anonymous(), false, emptyList()).use { client ->
                val repository = fixture.serve(registry, client.blocking)
                runBlocking { verifyImage(client, repository, fixture.digest, policy) }.verified shouldBe true
            }
        }
    }

    @Test
    fun `an unknown layer media type is reported as unsupported`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".sig")
        val manifest = fixture.manifest(tag)
        fixture.manifests[tag] =
            manifest.copy(layers = manifest.layers.map { it.copy(mediaType = "application/vnd.example.signature") }).encode()

        val entry = verify(fixture).entries.first()

        entry.verified shouldBe false
        entry.reason shouldBe "unsupported cosign layer media type application/vnd.example.signature"
        entry.source shouldBe SignatureSource.COSIGN_TAG
    }

    @Test
    fun `broken annotations and blobs are reported per entry`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val sig = fixture.cosignTag(".sig")
        val att = fixture.cosignTag(".att")
        fixture.setLayerAnnotation(sig, 0, Cosign.CERTIFICATE, "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----")
        fixture.setLayerAnnotation(att, 0, Cosign.BUNDLE, "{not json")
        fixture.replaceLayerBlob(att, 1, """{"payloadType":"x","signatures":[]}""".encodeToByteArray())
        fixture.setLayerAnnotation(att, 2, Cosign.RFC3161_TIMESTAMP, """{"SignedRFC3161Timestamp":"AAAA"}""")

        val entries = verify(fixture).entries

        entries shouldHaveSize 4
        entries[0].reason!! shouldStartWith "malformed certificate annotation"
        entries[1].reason!! shouldStartWith "malformed Rekor bundle annotation"
        entries[2].reason shouldBe "DSSE envelope without a payload"
        entries[3].reason!! shouldStartWith "malformed RFC 3161 timestamp"
    }

    @Test
    fun `a signature tag that is an index is reported`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val index = ImageIndex(mediaType = MediaTypes.OCI_INDEX, manifests = emptyList()).encode()
        fixture.manifests[fixture.cosignTag(".sig")] = index

        val entry = verify(fixture).entries.first()

        entry.reason shouldBe "tag ${fixture.cosignTag(".sig")} is not an image manifest"
    }

    @Test
    fun `broken referrer bundles are reported, other referrers ignored`() {
        val fixture = SigstoreFixture.GITHUB_MCP
        val garbage = "{\"mediaType\":\"application/vnd.dev.sigstore.bundle.v0.3+json\"}".encodeToByteArray()
        val noContent = """{"verificationMaterial":{"certificate":{"rawBytes":"AAAA"}}}""".encodeToByteArray()
        val noLayers = ImageManifest(mediaType = MediaTypes.OCI_MANIFEST, artifactType = BUNDLE_V3, config = Descriptor.EMPTY).encode()
        fun bundleManifest(blob: ByteArray) = ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            artifactType = BUNDLE_V3,
            config = Descriptor.EMPTY,
            layers = listOf(Descriptor(BUNDLE_V3, Digest.of(blob), blob.size.toLong())),
        ).encode()
        val referrers = listOf(bundleManifest(garbage), bundleManifest(noContent), noLayers)
        listOf(garbage, noContent).forEach { fixture.blobs[Digest.of(it).hex] = it }
        referrers.forEach { fixture.manifests[Digest.of(it).hex] = it }
        val other = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(noLayers), noLayers.size.toLong(), artifactType = "application/spdx+json")
        val index = ImageIndex(
            mediaType = MediaTypes.OCI_INDEX,
            manifests =
            referrers.map { Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(it), it.size.toLong(), artifactType = BUNDLE_V3) } + other,
        )
        fixture.manifests["sha256-${fixture.digest.hex}"] = index.encode()

        val entries =
            withServed(fixture) { client, repository -> verifyImage(client, repository, fixture.digest, VerificationPolicy()) }.entries
                .filter { it.source == SignatureSource.REFERRER_BUNDLE }

        entries shouldHaveSize 3
        entries[0].reason shouldBe "bundle without verificationMaterial"
        entries[2].reason shouldBe "referrer has no bundle layer"
        entries[1].reason!! shouldStartWith "malformed bundle certificate"
    }

    @Test
    fun `bundles without a message signature or envelope, or with other digests, are reported`() {
        val certificate = """{"certificate":{"rawBytes":"${SyntheticSigstore.base64(chainguardLeaf().encoded)}"}}"""
        val empty = """{"verificationMaterial":$certificate}"""
        val sha512 = """{"verificationMaterial":$certificate,""" +
            """"messageSignature":{"messageDigest":{"algorithm":"SHA2_512","digest":"AAAA"},"signature":"AAAA"}}"""

        runCatching { bundleMaterial(empty.encodeToByteArray(), "x") }.exceptionOrNull()?.message shouldBe
            "bundle has neither a messageSignature nor a dsseEnvelope"
        runCatching { bundleMaterial(sha512.encodeToByteArray(), "x") }.exceptionOrNull()?.message shouldBe
            "unsupported message digest SHA2_512"
    }

    @Test
    fun `a message signature bundle binds to the image digest`() {
        val keys = SyntheticSigstore.ecKey()
        val digest = Digest.of("message".encodeToByteArray())
        fun bundle(signed: ByteArray): ByteArray {
            val signature = Signature.getInstance("NONEwithECDSA").run {
                initSign(keys.private)
                update(signed)
                sign()
            }
            return (
                """{"mediaType":"application/vnd.dev.sigstore.bundle.v0.3+json","verificationMaterial":{"publicKey":{"hint":"k"}},""" +
                    """"messageSignature":{"messageDigest":{"algorithm":"SHA2_256","digest":"${SyntheticSigstore.base64(signed)}"},""" +
                    """"signature":"${SyntheticSigstore.base64(signature)}"}}"""
                ).encodeToByteArray()
        }
        val policy = VerificationPolicy(publicKey = keys.public, requireTransparencyLog = false)

        verifyMaterial(bundleMaterial(bundle(digest.hex.hexToByteArray()), "x"), digest, policy, TrustedRoot.embedded()).verified shouldBe
            true
        val other = sha256("other".encodeToByteArray())
        verifyMaterial(bundleMaterial(bundle(other), "x"), digest, policy, TrustedRoot.embedded()).reason shouldBe
            "signature is for sha256:${other.toHexString()}, not $digest"
        val rsa = VerificationPolicy(publicKey = SyntheticSigstore.rsaKey().public, requireTransparencyLog = false)
        verifyMaterial(bundleMaterial(bundle(other), "x"), digest, rsa, TrustedRoot.embedded()).reason shouldBe
            "message signatures are only supported for ECDSA keys, not RSA"
    }

    @Test
    fun `an attestation with another payload type is not verified`() {
        val keys = SyntheticSigstore.ecKey()
        val digest = Digest.of("x".encodeToByteArray())
        val unsigned = DsseEnvelope("text/plain", "hello".encodeToByteArray(), emptyList())
        val envelope =
            DsseEnvelope("text/plain", unsigned.payload, listOf(DsseSignature(SyntheticSigstore.sign(keys.private, unsigned.pae()), null)))
        val material = SignatureMaterial(
            SignatureKind.ATTESTATION,
            SignatureSource.COSIGN_TAG,
            "x",
            SignedContent.Envelope(envelope),
            null,
            emptyList(),
            emptyList(),
            null,
        )

        verifyMaterial(
            material,
            digest,
            VerificationPolicy(publicKey = keys.public, requireTransparencyLog = false),
            TrustedRoot.embedded(),
        ).reason shouldBe
            "unsupported DSSE payload type text/plain"
    }

    private fun chainguardLeaf() = SigstoreFixture.CHAINGUARD.let {
        parseCertificates(it.layer(it.cosignTag(".sig"), 0).annotations.getValue(Cosign.CERTIFICATE)).single()
    }

    private companion object {
        const val BUNDLE_V3 = "application/vnd.dev.sigstore.bundle.v0.3+json"
    }
}
