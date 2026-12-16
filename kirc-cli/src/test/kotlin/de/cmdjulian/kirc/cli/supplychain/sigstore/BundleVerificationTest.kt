package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.GITHUB_ISSUER
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.GITHUB_MCP_IDENTITY
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.withServed
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * The cosign 3 Sigstore bundle (v0.3, DSSE, Rekor v1 entry with SET, inclusion proof and checkpoint, RFC 3161
 * timestamp) attached as a referrer to ghcr.io/github/github-mcp-server.
 */
class BundleVerificationTest {
    private val fixture = SigstoreFixture.GITHUB_MCP
    private val policy = VerificationPolicy(identity = GITHUB_MCP_IDENTITY, issuer = GITHUB_ISSUER)
    private val bundleBlob = fixture.blobs.getValue("d66e06629087f7f37799c870ecd3d8ba9c3a60a4106281a915139f3619adb4b6")
    private val bundle: JsonObject = Json.parseToJsonElement(bundleBlob.decodeToString()).jsonObject

    private fun verifyBundle(json: JsonObject, policy: VerificationPolicy = this.policy): SignatureReport =
        verifyMaterial(bundleMaterial(json.toString().encodeToByteArray(), "bundle"), fixture.digest, policy, TrustedRoot.embedded())

    /** [bundle] with the value at [path] (object keys, array indexes) replaced by the result of [change]. */
    private fun edit(json: JsonElement, path: List<Any>, change: (JsonElement) -> JsonElement): JsonElement {
        if (path.isEmpty()) return change(json)
        return when (val key = path.first()) {
            is String -> JsonObject((json as JsonObject) + (key to edit(json.getValue(key), path.drop(1), change)))

            is Int -> JsonArray(
                (json as JsonArray).mapIndexed { index, element -> if (index == key) edit(element, path.drop(1), change) else element },
            )

            else -> error("bad path element $key")
        }
    }

    private fun tampered(vararg path: Any, change: (JsonElement) -> JsonElement): JsonObject =
        edit(bundle, path.toList(), change).jsonObject

    private fun flipBase64(element: JsonElement): JsonElement {
        val bytes = Base64.getDecoder().decode((element as JsonPrimitive).content)
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        return JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
    }

    @Test
    fun `the referrer bundle and the cosign tag signature are both found and verified`() {
        val report = withServed(fixture) { client, repository -> verifyImage(client, repository, fixture.digest, policy) }

        report.verified shouldBe true
        report.entries.map { it.source } shouldContainExactly listOf(SignatureSource.COSIGN_TAG, SignatureSource.REFERRER_BUNDLE)
        val referrer = report.entries.last()
        referrer.verified shouldBe true
        report.attestations shouldBe emptyList()
        report.status shouldBe VerificationStatus.VERIFIED_IDENTITY
        referrer.predicateType shouldBe COSIGN_SIGN_PREDICATE
        referrer.identity shouldBe GITHUB_MCP_IDENTITY
        referrer.tlogIndex shouldBe 4081102076
        referrer.integratedTime shouldBe "2026-11-24T15:19:53Z"
        referrer.timestamp shouldBe "2026-11-24T15:19:53Z"
        referrer.artifact shouldBe "sha256:71ecbf5a354d855b3fc7d6b834ce02161f932229edc032adf513044acd191478"
    }

    @Test
    fun `the bundle verifies on its own`() {
        verifyBundle(bundle).verified shouldBe true
    }

    @Test
    fun `a tampered inclusion proof hash does not verify`() {
        val report = verifyBundle(tampered("verificationMaterial", "tlogEntries", 0, "inclusionProof", "hashes", 3, change = ::flipBase64))

        report.verified shouldBe false
        report.reason shouldBe "inclusion proof does not match the root hash"
    }

    @Test
    fun `a proof of the wrong length does not verify`() {
        val report = verifyBundle(
            tampered("verificationMaterial", "tlogEntries", 0, "inclusionProof", "hashes") { JsonArray((it as JsonArray).dropLast(1)) },
        )

        report.reason!! shouldStartWith "malformed inclusion proof"
    }

    @Test
    fun `a checkpoint of another tree does not verify`() {
        val report = verifyBundle(
            tampered("verificationMaterial", "tlogEntries", 0, "inclusionProof", "checkpoint", "envelope") {
                JsonPrimitive((it as JsonPrimitive).content.replace("\n3959197817\n", "\n3959197818\n"))
            },
        )

        report.reason shouldBe "checkpoint does not match the inclusion proof's tree"
    }

    @Test
    fun `a checkpoint with a forged signature does not verify`() {
        val report = verifyBundle(
            tampered("verificationMaterial", "tlogEntries", 0, "inclusionProof", "checkpoint", "envelope") { envelope ->
                val text = (envelope as JsonPrimitive).content
                val line = text.lines().first { it.startsWith("— ") }
                val signature = line.substringAfterLast(' ')
                JsonPrimitive(text.replace(signature, (flipBase64(JsonPrimitive(signature)) as JsonPrimitive).content))
            },
        )

        report.reason shouldBe "checkpoint is not signed by the transparency log"
    }

    @Test
    fun `a tampered RFC 3161 timestamp does not verify`() {
        val report = verifyBundle(
            tampered("verificationMaterial", "timestampVerificationData", "rfc3161Timestamps", 0, "signedTimestamp") { element ->
                val bytes = Base64.getDecoder().decode((element as JsonPrimitive).content)
                // a byte of the TSTInfo's serial number: the message digest no longer matches
                bytes[bytes.indexOfSubsequence(byteArrayOf(0x02, 0x15)) + 3] = 0
                JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
            },
        )

        report.verified shouldBe false
        report.reason shouldBe "timestamp message digest differs"
    }

    @Test
    fun `an envelope signature that does not verify is skipped for one that does`() {
        val signatures =
            tampered("dsseEnvelope", "signatures") {
                JsonArray(listOf(JsonObject(mapOf("sig" to JsonPrimitive("AAAA")))) + (it as JsonArray))
            }

        verifyBundle(signatures).verified shouldBe true
    }

    @Test
    fun `a timestamp over another signature does not verify`() {
        val material = bundleMaterial(bundleBlob, "bundle")

        val error =
            runCatching { verifyTimestamp(material.timestamps.single(), "other signature".encodeToByteArray(), TrustedRoot.embedded()) }

        error.exceptionOrNull()?.message shouldBe "timestamp is not over this signature"
    }

    @Test
    fun `a timestamp is not trusted without the timestamp authority`() {
        val embedded = String(TrustedRoot::class.java.getResourceAsStream(TrustedRoot.EMBEDDED_RESOURCE)!!.readAllBytes())
        val json = Json.parseToJsonElement(embedded).jsonObject
        val root = TrustedRoot.parse(JsonObject(json + ("timestampAuthorities" to JsonArray(emptyList()))).toString())

        val report = verifyMaterial(bundleMaterial(bundleBlob, "bundle"), fixture.digest, policy, root)

        report.reason shouldBe "timestamp signature does not verify"
    }

    @Test
    fun `a bundle with a key hint needs a public key`() {
        val material =
            tampered("verificationMaterial") {
                JsonObject((it as JsonObject) - "certificate" + ("publicKey" to JsonObject(mapOf("hint" to JsonPrimitive("abc")))))
            }

        verifyBundle(material).reason shouldBe "signed with a key: pass its public key to verify"
    }

    @Test
    fun `an older bundle with a certificate chain is read`() {
        val material = tampered("verificationMaterial") { verification ->
            val certificate = (verification as JsonObject).getValue("certificate")
            JsonObject(
                verification - "certificate" +
                    ("x509CertificateChain" to JsonObject(mapOf("certificates" to JsonArray(listOf(certificate))))),
            )
        }

        val v2 = JsonObject(material + ("mediaType" to JsonPrimitive("application/vnd.dev.sigstore.bundle+json;version=0.2")))
        verifyBundle(v2).verified shouldBe
            true
    }

    private fun ByteArray.indexOfSubsequence(needle: ByteArray): Int =
        (0..size - needle.size).first { start -> needle.indices.all { this[start + it] == needle[it] } }
}
