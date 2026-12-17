package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.cli.supplychain.sigstore.SyntheticSigstore.path
import de.cmdjulian.kirc.cli.supplychain.sigstore.SyntheticSigstore.treeHash
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.Instant

/** DER reading, RFC 6962 proofs, log entry bodies, DSSE and timestamps in isolation. */
class SigstorePrimitivesTest {
    @Test
    fun `DER elements decode`() {
        Der.parse(byteArrayOf(0x06, 0x03, 0x2A, 0x86.toByte(), 0x48)).oid() shouldBe "1.2.840"
        Der.parse(byteArrayOf(0x06, 0x03, 0x55, 0x1D, 0x25)).oid() shouldBe "2.5.29.37"
        Der.parse(byteArrayOf(0x06, 0x01, 0x00)).oid() shouldBe "0.0"
        Der.parse(byteArrayOf(0x06, 0x02, 0x88.toByte(), 0x37)).oid() shouldBe "2.999"
        Der.parse(byteArrayOf(0x02, 0x02, 0x01, 0x00)).integer() shouldBe BigInteger.valueOf(256)
        Der.parse(generalizedTime("20261124151953Z")).generalizedTime() shouldBe Instant.parse("2026-11-24T15:19:53Z")
        Der.parse(generalizedTime("20261124151953.25Z")).generalizedTime() shouldBe Instant.parse("2026-11-24T15:19:53.250Z")
        val long = ByteArray(200) { 7 }
        val element = Der.parse(byteArrayOf(0x04, 0x81.toByte(), 200.toByte()) + long)
        element.content shouldBe long
        element.encoded.size shouldBe 203
        Der.parse(byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02)).children().map { it.integer().toInt() } shouldBe listOf(1, 2)
    }

    @Test
    fun `malformed DER is rejected`() {
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04)) }.message shouldBe "truncated DER element"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x05, 0x01)) }.message shouldBe "truncated DER content"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x01, 0x01, 0x00)) }.message shouldBe
            "trailing data after the DER element"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x1F, 0x01, 0x01)) }.message shouldBe
            "multi-octet DER tags are not supported"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x80.toByte())) }.message shouldBe
            "unsupported DER length encoding"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x82.toByte(), 0x01)) }.message shouldBe "truncated DER length"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x00)).children() }.message!! shouldStartWith
            "DER element 0x4 is not constructed"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x00)).oid() }.message!! shouldStartWith
            "expected an OBJECT IDENTIFIER"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x00)).integer() }.message!! shouldStartWith
            "expected an INTEGER"
        shouldThrow<IllegalArgumentException> { Der.parse(byteArrayOf(0x04, 0x00)).generalizedTime() }.message!! shouldStartWith
            "expected a GeneralizedTime"
        shouldThrow<IllegalArgumentException> { Der.parse(generalizedTime("2026112415Z")).generalizedTime() }.message!! shouldStartWith
            "unsupported GeneralizedTime"
        val comma = Der.parse(generalizedTime("20261124151953,5Z"))
        shouldThrow<IllegalArgumentException> { comma.generalizedTime() }.message!! shouldStartWith
            "unsupported GeneralizedTime"
    }

    @Test
    fun `RFC 6962 inclusion proofs compute the tree root for every leaf`() {
        (1..9).forEach { size ->
            val leaves = (0 until size).map { hashLeaf("leaf $it".encodeToByteArray()) }
            val root = treeHash(leaves)
            leaves.indices.forEach { index ->
                rootFromInclusionProof(index.toLong(), size.toLong(), leaves[index], path(index, leaves)) shouldBe root
            }
        }
    }

    @Test
    fun `malformed inclusion proofs compute no root`() {
        val leaves = (0 until 5).map { hashLeaf("leaf $it".encodeToByteArray()) }
        val proof = path(2, leaves)

        rootFromInclusionProof(5, 5, leaves[2], proof).shouldBeNull()
        rootFromInclusionProof(-1, 5, leaves[2], proof).shouldBeNull()
        rootFromInclusionProof(2, 5, leaves[2], proof.dropLast(1)).shouldBeNull()
        rootFromInclusionProof(2, 5, leaves[2], proof + proof.first()).shouldBeNull()
    }

    @Test
    fun `checkpoints without signatures or headers are rejected`() {
        val log = SyntheticSigstore.Log(SyntheticSigstore.ecKey())
        val proof = InclusionProof(0, 1, ByteArray(32), emptyList(), null)

        shouldThrow<SigstoreException> { verifyCheckpoint("origin\n1\nAAAA\n", proof, log.key.public) }.message shouldBe
            "malformed checkpoint: no signature"
        shouldThrow<SigstoreException> { verifyCheckpoint("origin\n1\n\n— x AAAA\n", proof, log.key.public) }.message shouldBe
            "malformed checkpoint: too few lines"
    }

    @Test
    fun `unsupported or incomplete log entry bodies are named`() {
        val keys = SyntheticSigstore.ecKey()
        val expected = ExpectedEntry(SignedContent.MessageDigest(ByteArray(32), ByteArray(8)), ByteArray(8), null, keys.public)
        val envelope = DsseEnvelope("application/vnd.in-toto+json", "{}".encodeToByteArray(), emptyList())
        val enveloped = ExpectedEntry(SignedContent.Envelope(envelope), ByteArray(8), null, keys.public)
        fun check(json: String, expected: ExpectedEntry = enveloped) = checkEntryBody(Json.parseToJsonElement(json).jsonObject, expected)

        check("""{"kind":"rekord","apiVersion":"0.0.1","spec":{}}""") shouldBe "unsupported entry kind rekord 0.0.1"
        check("""{"kind":"hashedrekord"}""") shouldBe "entry has no spec"
        check("""{"kind":"hashedrekord","apiVersion":"0.0.1","spec":{}}""", expected) shouldBe "artifact digest differs"
        check("""{"kind":"hashedrekord","apiVersion":"0.0.2","spec":{}}""") shouldBe "no hashedRekordV002"
        check("""{"kind":"dsse","apiVersion":"0.0.2","spec":{}}""") shouldBe "no dsseV002"
        check("""{"kind":"dsse","apiVersion":"0.0.1","spec":{}}""") shouldBe "payload digest differs"
        check("""{"kind":"intoto","apiVersion":"0.0.2","spec":{}}""") shouldBe "no content"
        val zero = ByteArray(32).toHexString()
        val sha256Only = """{"kind":"hashedrekord","apiVersion":"0.0.1","spec":{"data":{"hash":{"algorithm":"sha256","value":"$zero"}}}}"""
        check(sha256Only, expected) shouldBe
            "no signature"
        check(
            """{"kind":"hashedrekord","apiVersion":"0.0.1","spec":{"data":{"hash":{"algorithm":"sha256","value":"$zero"}},"signature":{"content":"AAAA"}}}""",
            expected,
        ) shouldBe "signature differs"
        // a message digest is SHA-256: an entry of another algorithm cannot record it
        val sha384Only = """{"kind":"hashedrekord","apiVersion":"0.0.1","spec":{"data":{"hash":{"algorithm":"sha384","value":"$zero"}}}}"""
        check(sha384Only, expected) shouldBe
            "artifact digest differs"
        val pem = SyntheticSigstore.base64(SyntheticSigstore.pem(keys.public).encodeToByteArray())
        val payloadHash = sha256(envelope.payload).toHexString()
        check(
            """{"kind":"intoto","apiVersion":"0.0.1","spec":{"publicKey":"$pem","content":{"payloadHash":{"algorithm":"sha256","value":"$payloadHash"}}}}""",
        ).shouldBeNull()
        check(
            """{"kind":"hashedrekord","apiVersion":"0.0.2","spec":{"hashedRekordV002":{"data":{"algorithm":"SHA2_256","digest":"${SyntheticSigstore.base64(
                ByteArray(32),
            )}"},""" +
                """"signature":{"content":"${SyntheticSigstore.base64(ByteArray(8))}","verifier":{"x509Certificate":{"rawBytes":"AAAA"}}}}}}""",
            expected,
        ) shouldBe "verifier differs"
    }

    @Test
    fun `entry kinds only record the content they log`() {
        val keys = SyntheticSigstore.ecKey()
        val payload = ExpectedEntry(SignedContent.Payload("{}".encodeToByteArray(), ByteArray(8)), ByteArray(8), null, keys.public)
        val zero = ByteArray(32).toHexString()
        fun check(json: String) = checkEntryBody(Json.parseToJsonElement(json).jsonObject, payload)

        // dsse and intoto entries log a DSSE envelope, never a plain payload signature
        check("""{"kind":"dsse","apiVersion":"0.0.1","spec":{"payloadHash":{"algorithm":"sha256","value":"$zero"}}}""") shouldBe
            "a dsse entry records a DSSE envelope, not this signature"
        check("""{"kind":"dsse","apiVersion":"0.0.2","spec":{}}""") shouldBe "a dsse entry records a DSSE envelope, not this signature"
        check("""{"kind":"intoto","apiVersion":"0.0.2","spec":{}}""") shouldBe "an intoto entry records a DSSE envelope, not this signature"
        check("""{"kind":"hashedrekord","apiVersion":"0.0.1","spec":{"data":{"hash":{"algorithm":"md5","value":"$zero"}}}}""") shouldBe
            "artifact digest differs"
    }

    @Test
    fun `a Rekor v2 hashedrekord of a DSSE envelope records the pre-authentication encoding's digest of its algorithm`() {
        val keys = SyntheticSigstore.ecKey()
        val envelope = DsseEnvelope("application/vnd.in-toto+json", "{}".encodeToByteArray(), emptyList())
        val signature = byteArrayOf(1, 2, 3)
        val expected = ExpectedEntry(SignedContent.Envelope(envelope), signature, null, keys.public)
        fun body(algorithm: String, digest: ByteArray) = Json.parseToJsonElement(
            """{"kind":"hashedrekord","apiVersion":"0.0.2","spec":{"hashedRekordV002":{"data":{"algorithm":"$algorithm",""" +
                """"digest":"${SyntheticSigstore.base64(digest)}"},"signature":{"content":"${SyntheticSigstore.base64(signature)}",""" +
                """"verifier":{"publicKey":{"rawBytes":"${SyntheticSigstore.base64(keys.public.encoded)}"}}}}}}""",
        ).jsonObject

        checkEntryBody(body("SHA2_256", sha256(envelope.pae())), expected).shouldBeNull()
        checkEntryBody(body("SHA2_384", digest("SHA-384", envelope.pae())), expected).shouldBeNull()
        checkEntryBody(body("SHA2_384", sha256(envelope.pae())), expected) shouldBe "artifact digest differs"
        checkEntryBody(body("SHA2_256", sha256(envelope.payload)), expected) shouldBe "artifact digest differs"
        checkEntryBody(body("UNKNOWN", sha256(envelope.pae())), expected) shouldBe "artifact digest differs"
    }

    @Test
    fun `the DSSE pre-authentication encoding counts bytes`() {
        val envelope = DsseEnvelope("application/vnd.in-toto+json", "héllo".encodeToByteArray(), emptyList())

        envelope.pae().decodeToString() shouldBe "DSSEv1 28 application/vnd.in-toto+json 6 héllo"
        shouldThrow<SigstoreException> { DsseEnvelope.parse(Json.parseToJsonElement("{}").jsonObject) }.message shouldBe
            "DSSE envelope without a payloadType"
        shouldThrow<SigstoreException> {
            DsseEnvelope.parse(Json.parseToJsonElement("""{"payloadType":"x","payload":"AAAA","signatures":[{"sig":""}]}""").jsonObject)
        }.message shouldBe "DSSE envelope without signatures"
    }

    @Test
    fun `malformed timestamps are rejected`() {
        val root = TrustedRoot.embedded()
        shouldThrow<SigstoreException> { verifyTimestamp(byteArrayOf(0x30, 0x00), ByteArray(1), root) }.message!! shouldStartWith
            "malformed RFC 3161 timestamp"
        shouldThrow<SigstoreException> { verifyTimestamp(byteArrayOf(0x04, 0x00), ByteArray(1), root) }.message!! shouldStartWith
            "malformed RFC 3161 timestamp"
        // a TimeStampResp with status rejection (2)
        shouldThrow<SigstoreException> {
            verifyTimestamp(byteArrayOf(0x30, 0x05, 0x30, 0x03, 0x02, 0x01, 0x02), ByteArray(1), TrustedRoot.embedded())
        }.message shouldBe "malformed RFC 3161 timestamp: timestamp request was not granted (status 2)"
    }

    @Test
    fun `base64 decoding accepts the URL-safe alphabet`() {
        decodeBase64("_-8") shouldBe byteArrayOf(0xFF.toByte(), 0xEF.toByte())
        shouldThrow<IllegalArgumentException> { decodeBase64("!!") }.message!! shouldStartWith "invalid base64"
        shouldThrow<SigstoreException> { base64("!!", "thing") }.message!! shouldStartWith "malformed thing"
    }

    private fun generalizedTime(text: String): ByteArray = byteArrayOf(0x18, text.length.toByte()) + text.encodeToByteArray()
}
