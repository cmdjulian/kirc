package de.cmdjulian.kirc.cli.supplychain.sigstore

import java.io.ByteArrayInputStream
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CertificateFactory
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PSSParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.Date

private const val EC_P256_BITS = 256
private const val EC_P384_BITS = 384
private const val PSS_SALT_LENGTH = 32

private val PEM_BLOCK = Regex("-----BEGIN ([A-Z0-9 ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----")

private const val OID_EC = "1.2.840.10045.2.1"
private const val OID_RSA = "1.2.840.113549.1.1.1"
private const val OID_RSA_PSS = "1.2.840.113549.1.1.10"
private const val OID_ED25519 = "1.3.101.112"

/**
 * The public key of [pem]: a `PUBLIC KEY` (SubjectPublicKeyInfo, as written by `cosign generate-key-pair`) of an
 * ECDSA (P-256, P-384, P-521), RSA or Ed25519 key, or the key of a `CERTIFICATE`.
 *
 * @throws IllegalArgumentException if [pem] holds no such key
 */
internal fun loadPublicKey(pem: String): PublicKey {
    val blocks = pemBlocks(pem)
    blocks.firstOrNull { it.first == "PUBLIC KEY" }?.let { return publicKeyFromSpki(it.second) }
    blocks.firstOrNull { it.first == "CERTIFICATE" }?.let { return parseCertificate(it.second).publicKey }
    val types = blocks.map { it.first }
    require(types.isNotEmpty()) { "no PEM block found; expected a PUBLIC KEY" }
    throw IllegalArgumentException("unsupported PEM block ${types.joinToString()}; expected a PUBLIC KEY (SubjectPublicKeyInfo)")
}

/** The (type, DER content) of each PEM block of [pem]. */
internal fun pemBlocks(pem: String): List<Pair<String, ByteArray>> = PEM_BLOCK.findAll(pem).map { match ->
    match.groupValues[1] to Base64.getMimeDecoder().decode(match.groupValues[2].filterNot(Char::isWhitespace))
}.toList()

/** The certificates of the `CERTIFICATE` blocks of [pem], in order. */
internal fun parseCertificates(pem: String): List<X509Certificate> =
    pemBlocks(pem).filter { it.first == "CERTIFICATE" }.map { parseCertificate(it.second) }

/** The X.509 certificate of [der]. */
internal fun parseCertificate(der: ByteArray): X509Certificate =
    CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

/**
 * The public key of the SubjectPublicKeyInfo [der]; the key algorithm is taken from its AlgorithmIdentifier (EC, RSA,
 * RSASSA-PSS or Ed25519).
 */
internal fun publicKeyFromSpki(der: ByteArray): PublicKey {
    val algorithm = try {
        Der.parse(der).children()[0].children()[0].oid()
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("malformed public key: ${e.message}", e)
    } catch (e: IndexOutOfBoundsException) {
        throw IllegalArgumentException("malformed public key", e)
    }
    val keyAlgorithm = when (algorithm) {
        OID_EC -> "EC"
        OID_RSA -> "RSA"
        OID_RSA_PSS -> "RSASSA-PSS"
        OID_ED25519 -> "Ed25519"
        else -> throw IllegalArgumentException("unsupported public key algorithm $algorithm")
    }
    return try {
        KeyFactory.getInstance(keyAlgorithm).generatePublic(X509EncodedKeySpec(der))
    } catch (e: GeneralSecurityException) {
        throw IllegalArgumentException("malformed $keyAlgorithm public key: ${e.message}", e)
    }
}

/** The fingerprint of [key]: `sha256:` and the hex SHA-256 of its SubjectPublicKeyInfo. */
internal fun fingerprint(key: PublicKey): String = "sha256:" + sha256(key.encoded).toHexString()

/** The SHA-256 of [bytes]. */
internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

/** The digest of [bytes] with the JCA [algorithm] (`SHA-256`, ...). */
internal fun digest(algorithm: String, bytes: ByteArray): ByteArray = MessageDigest.getInstance(algorithm).digest(bytes)

/** [text] decoded as standard or URL-safe base64, with or without padding. */
internal fun decodeBase64(text: String): ByteArray = try {
    Base64.getDecoder().decode(text)
} catch (e: IllegalArgumentException) {
    try {
        Base64.getUrlDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("invalid base64: ${e.message}", e)
    }
}

/**
 * The JCA signature algorithms a Sigstore signer uses for [key], most likely first: ECDSA with the hash of the curve's
 * size (as cosign does), RSA PKCS#1 v1.5 then PSS with SHA-256, pure Ed25519.
 */
private fun signatureAlgorithms(key: PublicKey): List<Pair<String, PSSParameterSpec?>> = when (key) {
    is ECPublicKey -> when (key.params.curve.field.fieldSize) {
        in 0..EC_P256_BITS -> listOf("SHA256withECDSA" to null)
        in EC_P256_BITS + 1..EC_P384_BITS -> listOf("SHA384withECDSA" to null, "SHA256withECDSA" to null)
        else -> listOf("SHA512withECDSA" to null, "SHA256withECDSA" to null)
    }

    is RSAPublicKey -> listOf(
        "SHA256withRSA" to null,
        "RSASSA-PSS" to PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSS_SALT_LENGTH, 1),
    )

    else -> listOf((if (key.algorithm == "EdDSA" || key.algorithm == "Ed25519") "Ed25519" else key.algorithm) to null)
}

/** Whether [signature] is a signature of [key] over [data] (see [signatureAlgorithms]); never throws. */
internal fun verifySignature(key: PublicKey, data: ByteArray, signature: ByteArray): Boolean =
    signatureAlgorithms(key).any { (algorithm, parameters) -> verifyWith(algorithm, parameters, key, data, signature) }

/** Whether [signature] is an ECDSA signature of [key] over the already computed [digest]; never throws. */
internal fun verifyPrehashed(key: PublicKey, digest: ByteArray, signature: ByteArray): Boolean =
    key is ECPublicKey && verifyWith("NONEwithECDSA", null, key, digest, signature)

/** Whether [signature] verifies with the JCA [algorithm]; never throws. */
internal fun verifyWith(algorithm: String, parameters: PSSParameterSpec?, key: PublicKey, data: ByteArray, signature: ByteArray): Boolean =
    try {
        val verifier = Signature.getInstance(algorithm)
        if (parameters != null) verifier.setParameter(parameters)
        verifier.initVerify(key)
        verifier.update(data)
        verifier.verify(signature)
    } catch (_: GeneralSecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

/**
 * Validates that [leaf] chains through [intermediates] to [root] with PKIX at [time] (revocation off: Sigstore
 * certificates are short-lived and have no revocation endpoints).
 *
 * @throws SigstoreException if no valid path exists
 */
internal fun validateCertificatePath(
    leaf: X509Certificate,
    intermediates: Collection<X509Certificate>,
    root: X509Certificate,
    time: Instant,
) {
    if (leaf == root) {
        try {
            leaf.checkValidity(Date.from(time))
        } catch (e: GeneralSecurityException) {
            throw SigstoreException("certificate is not valid at $time", e)
        }
        return
    }
    val selector = X509CertSelector().apply { certificate = leaf }
    try {
        val parameters = PKIXBuilderParameters(setOf(TrustAnchor(root, null)), selector).apply {
            isRevocationEnabled = false
            date = Date.from(time)
            addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(intermediates + leaf)))
        }
        CertPathBuilder.getInstance("PKIX").build(parameters)
    } catch (e: GeneralSecurityException) {
        throw SigstoreException("no valid certificate path at $time: ${e.message}", e)
    }
}
