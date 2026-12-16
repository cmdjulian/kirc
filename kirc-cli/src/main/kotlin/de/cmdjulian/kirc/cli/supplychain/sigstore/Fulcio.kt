package de.cmdjulian.kirc.cli.supplychain.sigstore

import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.time.Instant

private const val OID_ISSUER_V2 = "1.3.6.1.4.1.57264.1.8"
private const val OID_ISSUER_V1 = "1.3.6.1.4.1.57264.1.1"
private const val OID_CODE_SIGNING = "1.3.6.1.5.5.7.3.3"
private const val SAN_OTHER_NAME = 0
private const val SAN_EMAIL = 1
private const val SAN_URI = 6

/**
 * The identity of the Fulcio certificate [certificate]: the first email, URI or other name (Fulcio's username) of its
 * subject alternative names, and its issuer from extension 1.3.6.1.4.1.57264.1.8 (a DER UTF8String), else from the
 * deprecated 1.3.6.1.4.1.57264.1.1 (raw string).
 */
internal fun signerIdentity(certificate: X509Certificate): SignerIdentity {
    val names = try {
        certificate.subjectAlternativeNames.orEmpty()
    } catch (_: CertificateParsingException) {
        emptyList()
    }
    val identity = names.firstNotNullOfOrNull { name ->
        when (name[0] as? Int) {
            SAN_EMAIL, SAN_URI -> name[1] as? String
            SAN_OTHER_NAME -> (name[1] as? ByteArray)?.let(::otherNameValue)
            else -> null
        }
    }
    val issuer = extensionString(certificate, OID_ISSUER_V2, der = true) ?: extensionString(certificate, OID_ISSUER_V1, der = false)
    return SignerIdentity(identity, issuer)
}

/** The value of extension [oid]: its content as a DER string ([der]) or as raw UTF-8 octets. */
private fun extensionString(certificate: X509Certificate, oid: String, der: Boolean): String? {
    val wrapped = certificate.getExtensionValue(oid) ?: return null
    return runCatching {
        val value = Der.parse(wrapped).content
        if (der) Der.parse(value).text() else value.decodeToString()
    }.getOrNull()
}

/** The string of an otherName general name (`[0] { OID, [0] EXPLICIT value }`), searching for its innermost string. */
private fun otherNameValue(encoded: ByteArray): String? = runCatching {
    var element = Der.parse(encoded)
    while (element.tag != Der.UTF8_STRING) {
        element = element.children().last()
    }
    element.text()
}.getOrNull()

private const val OID_GITHUB_TRIGGER = "1.3.6.1.4.1.57264.1.2"
private const val OID_GITHUB_SHA = "1.3.6.1.4.1.57264.1.3"
private const val OID_GITHUB_WORKFLOW = "1.3.6.1.4.1.57264.1.4"
private const val OID_GITHUB_REPOSITORY = "1.3.6.1.4.1.57264.1.5"
private const val OID_GITHUB_REF = "1.3.6.1.4.1.57264.1.6"
private const val OID_SOURCE_REPOSITORY_URI = "1.3.6.1.4.1.57264.1.12"
private const val OID_SOURCE_REPOSITORY_DIGEST = "1.3.6.1.4.1.57264.1.13"
private const val OID_SOURCE_REPOSITORY_REF = "1.3.6.1.4.1.57264.1.14"
private const val OID_BUILD_CONFIG_URI = "1.3.6.1.4.1.57264.1.18"
private const val OID_BUILD_TRIGGER = "1.3.6.1.4.1.57264.1.20"
private const val OID_RUN_INVOCATION_URI = "1.3.6.1.4.1.57264.1.21"

/**
 * The CI workflow claims of the Fulcio certificate [certificate], or `null` if it has none: the DER-encoded extensions
 * 1.3.6.1.4.1.57264.1.12 to .21 (source repository, ref and digest, build config, trigger, run), falling back to the
 * deprecated raw GitHub extensions .2 to .6.
 */
internal fun workflowInfo(certificate: X509Certificate): WorkflowInfo? {
    fun claim(oid: String, deprecated: String?) =
        extensionString(certificate, oid, der = true) ?: deprecated?.let { extensionString(certificate, it, der = false) }
    val info = WorkflowInfo(
        repository = claim(OID_SOURCE_REPOSITORY_URI, null)
            ?: extensionString(certificate, OID_GITHUB_REPOSITORY, der = false)?.let { "https://github.com/$it" },
        ref = claim(OID_SOURCE_REPOSITORY_REF, OID_GITHUB_REF),
        sha = claim(OID_SOURCE_REPOSITORY_DIGEST, OID_GITHUB_SHA),
        trigger = claim(OID_BUILD_TRIGGER, OID_GITHUB_TRIGGER),
        workflow = claim(OID_BUILD_CONFIG_URI, OID_GITHUB_WORKFLOW),
        run = claim(OID_RUN_INVOCATION_URI, null),
    )
    return info.takeIf { it != WorkflowInfo() }
}

/**
 * Verifies that the Fulcio certificate [leaf] was valid at [time]: it must be a code signing certificate chaining to a
 * certificate authority of [root] whose validity window contains [time].
 *
 * @throws SigstoreException if it does not
 */
internal fun verifyFulcioCertificate(leaf: X509Certificate, root: TrustedRoot, time: Instant) {
    val usages = runCatching { leaf.extendedKeyUsage }.getOrNull()
    // Fulcio always sets the code signing usage; a leaf without it (or without the extension) is no signing certificate
    if (usages == null || OID_CODE_SIGNING !in usages) throw SigstoreException("certificate is not a code signing certificate")
    val authorities = root.certificateAuthorities.filter { time in it.validFor }
    if (authorities.isEmpty()) throw SigstoreException("no trusted certificate authority is valid at the signing time $time")
    val failures = authorities.map { authority ->
        runCatching { validateCertificatePath(leaf, authority.intermediates, authority.root, time) }.exceptionOrNull()
    }
    if (failures.none { it == null }) {
        val validity = "${leaf.notBefore.toInstant()} to ${leaf.notAfter.toInstant()}"
        val reason = if (time.isBefore(leaf.notBefore.toInstant()) || time.isAfter(leaf.notAfter.toInstant())) {
            "certificate (valid $validity) was not valid at the signing time $time"
        } else {
            "certificate does not chain to a trusted Fulcio root"
        }
        throw SigstoreException(reason)
    }
}
