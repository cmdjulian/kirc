package de.cmdjulian.kirc.cli.supplychain.sigstore

import java.math.BigInteger
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Instant

private const val OID_SIGNED_DATA = "1.2.840.113549.1.7.2"
private const val OID_TST_INFO = "1.2.840.113549.1.9.16.1.4"
private const val OID_CONTENT_TYPE = "1.2.840.113549.1.9.3"
private const val OID_MESSAGE_DIGEST = "1.2.840.113549.1.9.4"

private val DIGESTS = mapOf(
    "2.16.840.1.101.3.4.2.1" to "SHA-256",
    "2.16.840.1.101.3.4.2.2" to "SHA-384",
    "2.16.840.1.101.3.4.2.3" to "SHA-512",
)

private val SIGNATURE_ALGORITHMS = mapOf(
    "1.2.840.10045.4.3.2" to "SHA256withECDSA",
    "1.2.840.10045.4.3.3" to "SHA384withECDSA",
    "1.2.840.10045.4.3.4" to "SHA512withECDSA",
    "1.2.840.113549.1.1.11" to "SHA256withRSA",
    "1.2.840.113549.1.1.12" to "SHA384withRSA",
    "1.2.840.113549.1.1.13" to "SHA512withRSA",
    "1.3.101.112" to "Ed25519",
)

private const val OID_EC_PUBLIC_KEY = "1.2.840.10045.2.1"
private const val OID_RSA_ENCRYPTION = "1.2.840.113549.1.1.1"
private const val PKI_STATUS_GRANTED_WITH_MODS = 1

/**
 * Verifies the RFC 3161 timestamp [token] (a DER TimeStampResp or TimeStampToken) over [signature] and returns its
 * time: the TSTInfo's message imprint must be the hash of [signature], the signed attributes' message digest the hash
 * of the TSTInfo, the CMS signature must verify with the signing certificate (embedded in the token or the TSA's from
 * [root]) and that certificate must chain to a timestamp authority of [root] valid at the time.
 *
 * @throws SigstoreException if it does not verify or cannot be read
 */
internal fun verifyTimestamp(token: ByteArray, signature: ByteArray, root: TrustedRoot): Instant = try {
    TimestampToken.parse(token).verify(signature, root)
} catch (e: IllegalArgumentException) {
    throw SigstoreException("malformed RFC 3161 timestamp: ${e.message}", e)
} catch (e: IndexOutOfBoundsException) {
    throw SigstoreException("malformed RFC 3161 timestamp", e)
} catch (e: NoSuchElementException) {
    throw SigstoreException("malformed RFC 3161 timestamp", e)
} catch (e: CertificateException) {
    throw SigstoreException("malformed certificate in the RFC 3161 timestamp: ${e.message}", e)
}

/** The parts of a CMS SignedData timestamp token that verification needs. */
@Suppress("LongParameterList") // the parts of a timestamp token, one property each
private class TimestampToken(
    val tstInfo: ByteArray,
    val certificates: List<X509Certificate>,
    val digestAlgorithm: String,
    val signedAttributes: ByteArray,
    val messageDigest: ByteArray,
    val signatureAlgorithm: String,
    val signature: ByteArray,
    val serial: BigInteger?,
) {
    fun verify(signed: ByteArray, root: TrustedRoot): Instant {
        val info = Der.parse(tstInfo).children()
        val imprint = info[2].children()
        val imprintAlgorithm = digestName(imprint[0].children()[0].oid())
        if (!imprint[1].content.contentEquals(digest(imprintAlgorithm, signed))) {
            throw SigstoreException("timestamp is not over this signature")
        }
        val time = info[4].generalizedTime()
        if (!messageDigest.contentEquals(digest(digestAlgorithm, tstInfo))) throw SigstoreException("timestamp message digest differs")
        val candidates = certificates.filter { serial == null || it.serialNumber == serial } +
            root.timestampAuthorities.map { it.chain.first() }
        val signer = candidates.firstOrNull { verifyWith(signatureAlgorithm, null, it.publicKey, signedAttributes, signature) }
            ?: throw SigstoreException("timestamp signature does not verify")
        val authorities = root.timestampAuthorities.filter { time in it.validFor }
        val failures = authorities.mapNotNull { authority ->
            runCatching { validateCertificatePath(signer, authority.intermediates + certificates, authority.root, time) }.exceptionOrNull()
        }
        if (authorities.isEmpty() || failures.size == authorities.size) {
            throw SigstoreException("timestamp is not signed by a trusted timestamp authority at $time")
        }
        return time
    }

    companion object {
        fun parse(token: ByteArray): TimestampToken {
            val top = Der.parse(token)
            val parts = top.children()
            // a TimeStampResp is SEQUENCE { PKIStatusInfo, TimeStampToken }, a token SEQUENCE { OID, [0] SignedData }
            val contentInfo = if (parts.first().tag == Der.SEQUENCE) {
                val status = parts[0].children()[0].integer().toInt()
                require(status == 0 || status == PKI_STATUS_GRANTED_WITH_MODS) { "timestamp request was not granted (status $status)" }
                require(parts.size > 1) { "timestamp response without a token" }
                parts[1].children()
            } else {
                parts
            }
            require(contentInfo[0].oid() == OID_SIGNED_DATA) { "not a CMS SignedData" }
            val signedData = contentInfo[1].children()[0].children()
            val encapsulated = signedData[2].children()
            require(encapsulated[0].oid() == OID_TST_INFO) { "not a TSTInfo" }
            val tstInfo = encapsulated[1].children()[0].content
            val certificates = signedData.firstOrNull { it.tag == Der.CONTEXT_0 }?.children().orEmpty()
                .filter { it.tag == Der.SEQUENCE }
                .map { parseCertificate(it.encoded) }
            val signerInfo = signedData.last { it.tag == Der.SET }.children().first().children()
            val serial = signerInfo[1].takeIf { it.tag == Der.SEQUENCE }?.children()?.getOrNull(1)?.integer()
            val digestAlgorithm = digestName(signerInfo[2].children()[0].oid())
            val attributes = signerInfo.firstOrNull { it.tag == Der.CONTEXT_0 } ?: throw IllegalArgumentException("no signed attributes")
            val attributeValues = attributes.children().associate { attribute ->
                val (oid, values) = attribute.children()
                oid.oid() to values.children().first()
            }
            require(attributeValues[OID_CONTENT_TYPE]?.oid() == OID_TST_INFO) { "signed content type is not a TSTInfo" }
            val messageDigest =
                attributeValues[OID_MESSAGE_DIGEST]?.content ?: throw IllegalArgumentException("no message digest attribute")
            val afterAttributes = signerInfo.indexOf(attributes) + 1
            val signatureAlgorithmOid = signerInfo[afterAttributes].children()[0].oid()
            val signatureAlgorithm = SIGNATURE_ALGORITHMS[signatureAlgorithmOid] ?: when (signatureAlgorithmOid) {
                OID_EC_PUBLIC_KEY -> digestAlgorithm.replace("-", "") + "withECDSA"
                OID_RSA_ENCRYPTION -> digestAlgorithm.replace("-", "") + "withRSA"
                else -> throw IllegalArgumentException("unsupported signature algorithm $signatureAlgorithmOid")
            }
            val signature = signerInfo[afterAttributes + 1].content
            // the signature is over the DER SET OF the attributes, not their [0] IMPLICIT encoding
            val signedAttributes = attributes.encoded.also { it[0] = Der.SET.toByte() }
            return TimestampToken(
                tstInfo,
                certificates,
                digestAlgorithm,
                signedAttributes,
                messageDigest,
                signatureAlgorithm,
                signature,
                serial,
            )
        }

        private fun digestName(oid: String): String = DIGESTS[oid] ?: throw IllegalArgumentException("unsupported digest algorithm $oid")
    }
}
