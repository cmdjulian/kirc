package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.model.Descriptor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.cert.CertificateException
import java.security.cert.X509Certificate

/** A DSSE signature: the signature bytes and the optional key id. */
internal class DsseSignature(val signature: ByteArray, val keyId: String?)

/** A DSSE envelope: [payload] (decoded) of [payloadType] and its signatures. */
internal class DsseEnvelope(val payloadType: String, val payload: ByteArray, val signatures: List<DsseSignature>) {
    /** The DSSE pre-authentication encoding the signatures are over. */
    fun pae(): ByteArray {
        val type = payloadType.encodeToByteArray()
        return "DSSEv1 ${type.size} $payloadType ${payload.size} ".encodeToByteArray() + payload
    }

    companion object {
        /**
         * Parses the DSSE envelope JSON [json] (`payloadType`, base64 `payload`, `signatures[].sig`).
         *
         * @throws SigstoreException if it is not one
         */
        fun parse(json: JsonObject): DsseEnvelope {
            val payloadType = json.string("payloadType") ?: throw SigstoreException("DSSE envelope without a payloadType")
            val payload = json.string("payload") ?: throw SigstoreException("DSSE envelope without a payload")
            val signatures = json.objects("signatures").mapNotNull { signature ->
                signature.string("sig")?.takeIf { it.isNotEmpty() }?.let {
                    DsseSignature(base64(it, "DSSE signature"), signature.string("keyid"))
                }
            }
            if (signatures.isEmpty()) throw SigstoreException("DSSE envelope without signatures")
            return DsseEnvelope(payloadType, base64(payload, "DSSE payload"), signatures)
        }
    }
}

/** What was signed. */
internal sealed interface SignedContent {
    /** A signature over [payload] (cosign's simple signing JSON). */
    class Payload(val payload: ByteArray, val signature: ByteArray) : SignedContent

    /** A signature over an artifact of which only the SHA-256 [digest] is given (a bundle's message signature). */
    class MessageDigest(val digest: ByteArray, val signature: ByteArray) : SignedContent

    /** A DSSE envelope, usually of an in-toto statement. */
    class Envelope(val envelope: DsseEnvelope) : SignedContent
}

/**
 * Everything found about one signature or attestation, before verification: what was signed, the Fulcio [certificate]
 * (keyless), the transparency log entries and the RFC 3161 timestamps (DER).
 */
@Suppress("LongParameterList") // the parts of a signature, one property each
internal class SignatureMaterial(
    val kind: SignatureKind,
    val source: SignatureSource,
    val artifact: String,
    val content: SignedContent,
    val certificate: X509Certificate?,
    val tlogEntries: List<TlogEntry>,
    val timestamps: List<ByteArray>,
    val predicateType: String?,
)

/** cosign's layer annotations and media types. */
internal object Cosign {
    const val SIMPLE_SIGNING: String = "application/vnd.dev.cosign.simplesigning.v1+json"
    const val DSSE_ENVELOPE: String = "application/vnd.dsse.envelope.v1+json"
    const val SIGNATURE: String = "dev.cosignproject.cosign/signature"
    const val CERTIFICATE: String = "dev.sigstore.cosign/certificate"
    const val BUNDLE: String = "dev.sigstore.cosign/bundle"
    const val RFC3161_TIMESTAMP: String = "dev.sigstore.cosign/rfc3161timestamp"
    const val PREDICATE_TYPE: String = "predicateType"
}

/** The Sigstore bundle media types (`artifactType` of a referrer). */
internal object SigstoreBundle {
    /** Whether [mediaType] is a Sigstore bundle (v0.1 to v0.3). */
    fun isBundle(mediaType: String?): Boolean = mediaType != null &&
        (mediaType.startsWith("application/vnd.dev.sigstore.bundle.v0.") || mediaType.startsWith(BUNDLE_JSON_PREFIX))

    private const val BUNDLE_JSON_PREFIX = "application/vnd.dev.sigstore.bundle+json"
}

/** in-toto predicate type of cosign's own image signature in the bundle format (cosign 3 signs a statement). */
internal const val COSIGN_SIGN_PREDICATE: String = "https://sigstore.dev/cosign/sign/v1"

/**
 * The material of a layer of a cosign `.sig` or `.att` manifest ([kind]) with blob [blob].
 *
 * @throws SigstoreException if the layer is not a cosign signature or attestation or cannot be read
 */
internal fun cosignLayerMaterial(kind: SignatureKind, layer: Descriptor, blob: ByteArray): SignatureMaterial {
    val annotations = layer.annotations
    val content = when (layer.mediaType) {
        Cosign.SIMPLE_SIGNING -> {
            val signature =
                annotations[Cosign.SIGNATURE]?.takeIf { it.isNotEmpty() } ?: throw SigstoreException("layer has no signature annotation")
            SignedContent.Payload(blob, base64(signature, "signature annotation"))
        }

        Cosign.DSSE_ENVELOPE -> SignedContent.Envelope(DsseEnvelope.parse(parseObject(blob, "DSSE envelope")))

        else -> throw SigstoreException("unsupported cosign layer media type ${layer.mediaType}")
    }
    val certificate = annotations[Cosign.CERTIFICATE]?.takeIf { it.isNotBlank() }?.let { pem ->
        try {
            parseCertificates(pem).firstOrNull()
        } catch (e: CertificateException) {
            throw SigstoreException("malformed certificate annotation: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw SigstoreException("malformed certificate annotation: ${e.message}", e)
        }
    }
    val tlogEntries = annotations[Cosign.BUNDLE]?.takeIf { it.isNotBlank() }?.let { listOf(cosignBundleEntry(it)) }.orEmpty()
    val timestamps = annotations[Cosign.RFC3161_TIMESTAMP]?.takeIf { it.isNotBlank() }?.let { json ->
        val token = parseObject(json, "RFC 3161 timestamp annotation").string("SignedRFC3161Timestamp")
            ?: throw SigstoreException("RFC 3161 timestamp annotation without SignedRFC3161Timestamp")
        listOf(base64(token, "RFC 3161 timestamp"))
    }.orEmpty()
    val statementType = (content as? SignedContent.Envelope)?.let(::statementPredicateType)
    val predicateType = annotations[Cosign.PREDICATE_TYPE] ?: statementType
    // an in-toto statement signs a claim, not the image, even when it sits under the .sig tag; the kind comes from the
    // signed statement itself (an annotation is not signed), like the bundle path does
    val effectiveKind = if (content is SignedContent.Envelope && statementType != COSIGN_SIGN_PREDICATE) SignatureKind.ATTESTATION else kind
    return SignatureMaterial(
        effectiveKind,
        SignatureSource.COSIGN_TAG,
        layer.digest.toString(),
        content,
        certificate,
        tlogEntries,
        timestamps,
        predicateType,
    )
}

/** The Rekor entry of cosign's bundle annotation: `{"SignedEntryTimestamp", "Payload": {body, integratedTime, logIndex, logID}}`. */
private fun cosignBundleEntry(json: String): TlogEntry {
    val bundle = parseObject(json, "Rekor bundle annotation")
    val payload = bundle.obj("Payload") ?: throw SigstoreException("Rekor bundle annotation without a Payload")
    val logId = payload.string("logID") ?: throw SigstoreException("Rekor bundle annotation without a logID")
    return TlogEntry(
        logIndex = payload.long("logIndex") ?: throw SigstoreException("Rekor bundle annotation without a logIndex"),
        logId = runCatching { logId.hexToByteArray() }.getOrElse {
            throw SigstoreException("malformed logID in the Rekor bundle annotation")
        },
        integratedTime = payload.long("integratedTime"),
        body = payload.string("body") ?: throw SigstoreException("Rekor bundle annotation without a body"),
        signedEntryTimestamp = bundle.string("SignedEntryTimestamp")?.let { base64(it, "signed entry timestamp") },
        inclusionProof = null,
    )
}

/**
 * The material of the Sigstore bundle [blob] (protobuf JSON, v0.1 to v0.3) found as referrer [artifact].
 *
 * @throws SigstoreException if it is not a bundle this verifier can read
 */
internal fun bundleMaterial(blob: ByteArray, artifact: String): SignatureMaterial {
    val bundle = parseObject(blob, "Sigstore bundle")
    val material = bundle.obj("verificationMaterial") ?: throw SigstoreException("bundle without verificationMaterial")
    val certificate = try {
        val raw = material.obj("certificate")?.string("rawBytes")
            ?: material.obj("x509CertificateChain")?.objects("certificates")?.firstOrNull()?.string("rawBytes")
        raw?.let { parseCertificate(base64(it, "bundle certificate")) }
    } catch (e: CertificateException) {
        throw SigstoreException("malformed bundle certificate: ${e.message}", e)
    }
    val tlogEntries = material.objects("tlogEntries").map(::bundleEntry)
    val timestamps = material.obj("timestampVerificationData")?.objects("rfc3161Timestamps").orEmpty()
        .mapNotNull { it.string("signedTimestamp") }
        .map { base64(it, "RFC 3161 timestamp") }
    val messageSignature = bundle.obj("messageSignature")
    val dsse = bundle.obj("dsseEnvelope")
    val content = when {
        dsse != null -> SignedContent.Envelope(DsseEnvelope.parse(dsse))

        messageSignature != null -> {
            val digest = messageSignature.obj("messageDigest")
            if (digest?.string("algorithm") !=
                "SHA2_256"
            ) {
                throw SigstoreException("unsupported message digest ${digest?.string("algorithm")}")
            }
            SignedContent.MessageDigest(
                base64(digest.string("digest").orEmpty(), "message digest"),
                base64(
                    messageSignature.string("signature") ?: throw SigstoreException("message signature without a signature"),
                    "signature",
                ),
            )
        }

        else -> throw SigstoreException("bundle has neither a messageSignature nor a dsseEnvelope")
    }
    val predicateType = (content as? SignedContent.Envelope)?.let(::statementPredicateType)
    val kind = if (content is SignedContent.Envelope &&
        predicateType != COSIGN_SIGN_PREDICATE
    ) {
        SignatureKind.ATTESTATION
    } else {
        SignatureKind.SIGNATURE
    }
    return SignatureMaterial(kind, SignatureSource.REFERRER_BUNDLE, artifact, content, certificate, tlogEntries, timestamps, predicateType)
}

private fun bundleEntry(entry: JsonObject): TlogEntry {
    val proof = entry.obj("inclusionProof")?.let { proof ->
        InclusionProof(
            logIndex = proof.long("logIndex") ?: throw SigstoreException("inclusion proof without a logIndex"),
            treeSize = proof.long("treeSize") ?: throw SigstoreException("inclusion proof without a treeSize"),
            rootHash = base64(proof.string("rootHash").orEmpty(), "inclusion proof root hash"),
            hashes = (proof["hashes"] as? JsonArray).orEmpty().map {
                base64((it as? JsonPrimitive)?.content.orEmpty(), "inclusion proof hash")
            },
            checkpoint = proof.obj("checkpoint")?.string("envelope"),
        )
    }
    return TlogEntry(
        logIndex = entry.long("logIndex") ?: throw SigstoreException("transparency log entry without a logIndex"),
        logId = base64(entry.obj("logId")?.string("keyId") ?: throw SigstoreException("transparency log entry without a logId"), "logId"),
        integratedTime = entry.long("integratedTime"),
        body = entry.string("canonicalizedBody") ?: throw SigstoreException("transparency log entry without a canonicalizedBody"),
        signedEntryTimestamp = entry.obj("inclusionPromise")?.string("signedEntryTimestamp")?.let { base64(it, "signed entry timestamp") },
        inclusionProof = proof,
    )
}

/** The `predicateType` of the in-toto statement in [content], or `null` if it is none. */
private fun statementPredicateType(content: SignedContent.Envelope): String? =
    runCatching { parseObject(content.envelope.payload, "in-toto statement").string("predicateType") }.getOrNull()

/** [text] as base64, or a [SigstoreException] naming [what]. */
internal fun base64(text: String, what: String): ByteArray = try {
    decodeBase64(text)
} catch (e: IllegalArgumentException) {
    throw SigstoreException("malformed $what: ${e.message}", e)
}
