package de.cmdjulian.kirc.cli.supplychain.sigstore

import kotlinx.serialization.json.JsonObject
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.time.Instant

/** An RFC 6962 inclusion proof of a log entry, with the signed checkpoint (note) of the tree it proves against. */
internal class InclusionProof(
    val logIndex: Long,
    val treeSize: Long,
    val rootHash: ByteArray,
    val hashes: List<ByteArray>,
    val checkpoint: String?,
)

/**
 * A Rekor transparency log entry of a signature: [body] is the base64 canonicalized entry body, [signedEntryTimestamp]
 * the log's promise (SET) to include it, [inclusionProof] the proof that it is included. [integratedTime] is the
 * log's time of inclusion in epoch seconds (Rekor v1 only).
 */
internal class TlogEntry(
    val logIndex: Long,
    val logId: ByteArray,
    val integratedTime: Long?,
    val body: String,
    val signedEntryTimestamp: ByteArray?,
    val inclusionProof: InclusionProof?,
)

/**
 * What a log entry body must record for the signature it is presented with: what was signed ([content]), the
 * [signature] bytes and the verifier ([certificate] or [publicKey]).
 */
internal class ExpectedEntry(
    val content: SignedContent,
    val signature: ByteArray,
    val certificate: X509Certificate?,
    val publicKey: PublicKey,
) {
    /**
     * The digest a `hashedrekord` entry records for [content] with the JCA [algorithm] (`SHA-256`, ...): of the payload,
     * the message digest itself (SHA-256 only), or of the DSSE pre-authentication encoding the envelope signature is
     * over (Rekor v2 logs a DSSE envelope as a `hashedrekord`). `null` if [content] has no digest of that algorithm.
     */
    fun signedDigest(algorithm: String): ByteArray? = when (content) {
        is SignedContent.Payload -> digest(algorithm, content.payload)
        is SignedContent.MessageDigest -> content.digest.takeIf { algorithm == SHA_256 }
        is SignedContent.Envelope -> digest(algorithm, content.envelope.pae())
    }

    /** The SHA-256 of the DSSE payload a `dsse` or `intoto` entry records, or `null` if [content] is no envelope. */
    val dssePayloadSha256: ByteArray? get() = (content as? SignedContent.Envelope)?.let { sha256(it.envelope.payload) }
}

private const val SHA_256 = "SHA-256"

/** The JCA names of the hash algorithms of Rekor v1 (`sha256`) and the protobuf specs (`SHA2_256`). */
private val HASH_ALGORITHMS = mapOf(
    "sha256" to SHA_256,
    "sha384" to "SHA-384",
    "sha512" to "SHA-512",
    "SHA2_256" to SHA_256,
    "SHA2_384" to "SHA-384",
    "SHA2_512" to "SHA-512",
)

/** A verified log entry: its index and, for Rekor v1, its verified integration time. */
internal class VerifiedEntry(val logIndex: Long, val integratedTime: Instant?)

private const val LEAF_PREFIX: Byte = 0
private const val NODE_PREFIX: Byte = 1
private const val KEY_HINT_SIZE = 4
private const val CHECKPOINT_HEADER_LINES = 3
private val NOTE_SIGNATURE = Regex("^— (\\S+) (\\S+)$")

/**
 * Verifies [entry] against [root]: the log must be known (and its key valid at the integration time), the entry must be
 * proven by a valid signed entry timestamp or inclusion proof with a signed checkpoint (an invalid one fails even if the
 * other is valid), and its body must record [expected].
 *
 * @throws SigstoreException if it does not verify
 */
internal fun verifyTlogEntry(entry: TlogEntry, root: TrustedRoot, expected: ExpectedEntry): VerifiedEntry {
    val log = root.transparencyLog(entry.logId)
        ?: throw SigstoreException("transparency log ${entry.logId.toHexString()} is not in the trusted root")
    val integrated = entry.integratedTime?.takeIf { it > 0 }?.let(Instant::ofEpochSecond)
    if (integrated != null && integrated !in log.validFor) {
        throw SigstoreException("transparency log key is not valid at the integration time $integrated")
    }
    if (entry.signedEntryTimestamp == null && entry.inclusionProof == null) {
        throw SigstoreException("transparency log entry has neither a signed entry timestamp nor an inclusion proof")
    }
    if (entry.signedEntryTimestamp != null) {
        if (integrated == null) throw SigstoreException("signed entry timestamp without an integration time")
        verifySignedEntryTimestamp(entry, log)
    }
    entry.inclusionProof?.let { verifyInclusionProof(entry.body, it, log) }
    val body = try {
        parseObject(decodeBase64(entry.body), "transparency log entry body")
    } catch (e: IllegalArgumentException) {
        throw SigstoreException("malformed transparency log entry body: ${e.message}", e)
    }
    checkEntryBody(body, expected)?.let { throw SigstoreException("transparency log entry does not match the signature: $it") }
    // a time only a valid SET vouches for; an inclusion proof alone proves inclusion, not when
    return VerifiedEntry(entry.logIndex, integrated.takeIf { entry.signedEntryTimestamp != null })
}

/** The canonical JSON a Rekor v1 SET signs: keys sorted, no whitespace. */
internal fun signedEntryTimestampPayload(entry: TlogEntry): ByteArray =
    """{"body":"${entry.body}","integratedTime":${entry.integratedTime},"logID":"${entry.logId.toHexString()}","logIndex":${entry.logIndex}}"""
        .encodeToByteArray()

private fun verifySignedEntryTimestamp(entry: TlogEntry, log: TransparencyLog) {
    if (!verifySignature(log.key, signedEntryTimestampPayload(entry), entry.signedEntryTimestamp!!)) {
        throw SigstoreException("invalid signed entry timestamp of transparency log entry ${entry.logIndex}")
    }
}

/**
 * Verifies the RFC 6962 inclusion proof of the entry [body] (base64) and, if present, the checkpoint: a signed note of
 * the log whose tree size and root hash must be the proof's.
 */
private fun verifyInclusionProof(body: String, proof: InclusionProof, log: TransparencyLog) {
    val leaf = hashLeaf(decodeBase64(body))
    val root = rootFromInclusionProof(proof.logIndex, proof.treeSize, leaf, proof.hashes)
        ?: throw SigstoreException("malformed inclusion proof for index ${proof.logIndex} in a tree of ${proof.treeSize}")
    if (!root.contentEquals(proof.rootHash)) throw SigstoreException("inclusion proof does not match the root hash")
    val checkpoint = proof.checkpoint ?: throw SigstoreException("inclusion proof without a checkpoint")
    verifyCheckpoint(checkpoint, proof, log.key)
}

/** The RFC 6962 hash of a leaf. */
internal fun hashLeaf(data: ByteArray): ByteArray = sha256(byteArrayOf(LEAF_PREFIX) + data)

private fun hashChildren(left: ByteArray, right: ByteArray): ByteArray = sha256(byteArrayOf(NODE_PREFIX) + left + right)

/**
 * The root hash an RFC 6962 / RFC 9162 inclusion proof of [leafHash] at [index] in a tree of [treeSize] leaves
 * computes, or `null` if the proof has the wrong length.
 */
internal fun rootFromInclusionProof(index: Long, treeSize: Long, leafHash: ByteArray, proof: List<ByteArray>): ByteArray? {
    if (index < 0 || index >= treeSize) return null
    var fn = index
    var sn = treeSize - 1
    var result = leafHash
    for (node in proof) {
        if (sn == 0L) return null
        if (fn and 1L == 1L || fn == sn) {
            result = hashChildren(node, result)
            while (fn and 1L == 0L && fn != 0L) {
                fn = fn shr 1
                sn = sn shr 1
            }
        } else {
            result = hashChildren(result, node)
        }
        fn = fn shr 1
        sn = sn shr 1
    }
    return if (sn == 0L) result else null
}

/**
 * Verifies a checkpoint (a signed note: origin, tree size and base64 root hash lines, a blank line, then `— <name>
 * <base64 key hint and signature>` lines): it must name the proof's tree and carry a signature of [key] over the note
 * text.
 */
internal fun verifyCheckpoint(checkpoint: String, proof: InclusionProof, key: PublicKey) {
    val separator = checkpoint.indexOf("\n\n")
    if (separator < 0) throw SigstoreException("malformed checkpoint: no signature")
    val text = checkpoint.substring(0, separator + 1)
    val lines = text.lines().dropLast(1)
    if (lines.size < CHECKPOINT_HEADER_LINES) throw SigstoreException("malformed checkpoint: too few lines")
    val size = lines[1].toLongOrNull()
    val rootHash = runCatching { decodeBase64(lines[2]) }.getOrNull()
    if (size != proof.treeSize || rootHash == null || !rootHash.contentEquals(proof.rootHash)) {
        throw SigstoreException("checkpoint does not match the inclusion proof's tree")
    }
    val signatures = checkpoint.substring(separator + 2).lines().mapNotNull { NOTE_SIGNATURE.find(it.trim()) }
    val signed = signatures.any { match ->
        val bytes = runCatching { decodeBase64(match.groupValues[2]) }.getOrNull()
        bytes != null && bytes.size > KEY_HINT_SIZE &&
            verifySignature(key, text.encodeToByteArray(), bytes.copyOfRange(KEY_HINT_SIZE, bytes.size))
    }
    if (!signed) throw SigstoreException("checkpoint is not signed by the transparency log")
}

/**
 * Why the entry [body] does not record [expected], or `null` if it does. Supported kinds: `hashedrekord` 0.0.1 and
 * 0.0.2, `dsse` 0.0.1 and 0.0.2, `intoto` 0.0.1 and 0.0.2.
 */
internal fun checkEntryBody(body: JsonObject, expected: ExpectedEntry): String? {
    val kind = body.string("kind")
    val version = body.string("apiVersion")
    val spec = body.obj("spec") ?: return "entry has no spec"
    return when (kind) {
        "hashedrekord" -> if (version == "0.0.2") hashedRekordV2(spec, expected) else hashedRekordV1(spec, expected)
        "dsse" -> if (version == "0.0.2") dsseV2(spec, expected) else dsseV1(spec, expected)
        "intoto" -> intoto(spec, expected)
        else -> "unsupported entry kind $kind $version"
    }
}

private fun hashedRekordV1(spec: JsonObject, expected: ExpectedEntry): String? {
    // Rekor v1 logs a DSSE envelope as a dsse or intoto entry, never as a hashedrekord
    if (expected.content is SignedContent.Envelope) return "a DSSE envelope is not logged as a hashedrekord 0.0.1 entry"
    val hash = spec.obj("data")?.obj("hash")
    val signed = HASH_ALGORITHMS[hash?.string("algorithm")]?.let(expected::signedDigest)
    if (signed == null || hash?.string("value")?.lowercase() != signed.toHexString()) return "artifact digest differs"
    val signature = spec.obj("signature") ?: return "no signature"
    if (!sameBytes(signature.string("content"), expected.signature)) return "signature differs"
    return if (pemVerifierMatches(signature.obj("publicKey")?.string("content"), expected)) null else "verifier differs"
}

/** Rekor v2: the digest is of the payload, the message, or the DSSE pre-authentication encoding of an envelope. */
private fun hashedRekordV2(spec: JsonObject, expected: ExpectedEntry): String? {
    val rekord = spec.obj("hashedRekordV002") ?: return "no hashedRekordV002"
    val data = rekord.obj("data")
    val signed = HASH_ALGORITHMS[data?.string("algorithm")]?.let(expected::signedDigest)
    if (signed == null || !sameBytes(data?.string("digest"), signed)) return "artifact digest differs"
    val signature = rekord.obj("signature") ?: return "no signature"
    if (!sameBytes(signature.string("content"), expected.signature)) return "signature differs"
    return if (rawVerifierMatches(signature.obj("verifier"), expected)) null else "verifier differs"
}

private fun dsseV1(spec: JsonObject, expected: ExpectedEntry): String? {
    val payload = expected.dssePayloadSha256 ?: return "a dsse entry records a DSSE envelope, not this signature"
    val hash = spec.obj("payloadHash")
    if (hash?.string("algorithm") != "sha256" || hash.string("value")?.lowercase() != payload.toHexString()) {
        return "payload digest differs"
    }
    val matches = spec.objects("signatures").any {
        sameBytes(it.string("signature"), expected.signature) && pemVerifierMatches(it.string("verifier"), expected)
    }
    return if (matches) null else "signature or verifier differs"
}

private fun dsseV2(spec: JsonObject, expected: ExpectedEntry): String? {
    val payload = expected.dssePayloadSha256 ?: return "a dsse entry records a DSSE envelope, not this signature"
    val dsse = spec.obj("dsseV002") ?: return "no dsseV002"
    val hash = dsse.obj("payloadHash")
    if (hash?.string("algorithm") != "SHA2_256" || !sameBytes(hash.string("digest"), payload)) {
        return "payload digest differs"
    }
    val matches = dsse.objects("signatures").any {
        sameBytes(it.string("content"), expected.signature) && rawVerifierMatches(it.obj("verifier"), expected)
    }
    return if (matches) null else "signature or verifier differs"
}

private fun intoto(spec: JsonObject, expected: ExpectedEntry): String? {
    val payload = expected.dssePayloadSha256 ?: return "an intoto entry records a DSSE envelope, not this signature"
    val content = spec.obj("content") ?: return "no content"
    val hash = content.obj("payloadHash")
    if (hash?.string("algorithm") != "sha256" || hash.string("value")?.lowercase() != payload.toHexString()) {
        return "payload digest differs"
    }
    val signatures = content.obj("envelope")?.objects("signatures").orEmpty()
    if (signatures.isEmpty()) {
        // intoto 0.0.1 records only the verifier
        return if (pemVerifierMatches(spec.string("publicKey"), expected)) null else "verifier differs"
    }
    val matches = signatures.any { signature ->
        // intoto 0.0.2 base64-encodes the envelope's (already base64) signature once more
        val sig = signature.string("sig")
        val inner = sig?.let { runCatching { decodeBase64(it).decodeToString() }.getOrNull() }
        (sameBytes(sig, expected.signature) || sameBytes(inner, expected.signature)) &&
            pemVerifierMatches(signature.string("publicKey"), expected)
    }
    return if (matches) null else "signature or verifier differs"
}

private fun sameBytes(base64: String?, expected: ByteArray): Boolean =
    base64 != null && runCatching { decodeBase64(base64) }.getOrNull()?.contentEquals(expected) == true

/** Whether the base64 PEM verifier (a certificate or public key) is the expected certificate or key. */
private fun pemVerifierMatches(base64Pem: String?, expected: ExpectedEntry): Boolean {
    val pem = base64Pem?.let { runCatching { decodeBase64(it).decodeToString() }.getOrNull() } ?: return false
    val blocks = runCatching { pemBlocks(pem) }.getOrNull().orEmpty()
    return blocks.any { (type, der) -> derVerifierMatches(type == "CERTIFICATE", der, expected) }
}

/** Whether the protobuf JSON verifier (`x509Certificate` or `publicKey` raw bytes) is the expected certificate or key. */
private fun rawVerifierMatches(verifier: JsonObject?, expected: ExpectedEntry): Boolean {
    verifier?.obj("x509Certificate")?.string("rawBytes")?.let { raw ->
        return runCatching { decodeBase64(raw) }.getOrNull()?.let { derVerifierMatches(true, it, expected) } == true
    }
    val raw = verifier?.obj("publicKey")?.string("rawBytes") ?: return false
    return runCatching { decodeBase64(raw) }.getOrNull()?.let { derVerifierMatches(false, it, expected) } == true
}

private fun derVerifierMatches(certificate: Boolean, der: ByteArray, expected: ExpectedEntry): Boolean = if (certificate) {
    expected.certificate?.encoded?.contentEquals(der)
        ?: runCatching { parseCertificate(der).publicKey.encoded.contentEquals(expected.publicKey.encoded) }.getOrDefault(false)
} else {
    expected.publicKey.encoded.contentEquals(der)
}
