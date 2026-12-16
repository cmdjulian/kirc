package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.model.Digest
import kotlinx.serialization.json.JsonObject
import java.security.GeneralSecurityException
import java.security.PublicKey
import java.security.interfaces.ECPublicKey

private const val IN_TOTO_PAYLOAD_TYPE = "application/vnd.in-toto+json"

/**
 * Verifies [material] for the image [digest] against [policy] and [root] and reports the result; never throws for a
 * bad signature (the reason is in the report).
 */
internal fun verifyMaterial(material: SignatureMaterial, digest: Digest, policy: VerificationPolicy, root: TrustedRoot): SignatureReport {
    val signer = material.certificate?.let(::signerIdentity)
    val base = SignatureReport(
        source = material.source,
        verified = false,
        predicateType = material.predicateType,
        identity = signer?.identity,
        issuer = signer?.issuer,
        workflow = material.certificate?.let(::workflowInfo),
        keyFingerprint = policy.publicKey?.let(::fingerprint),
        artifact = material.artifact,
    )
    return try {
        MaterialVerification(material, digest, policy, root).run(base)
    } catch (e: SigstoreException) {
        base.copy(reason = e.message)
    } catch (e: GeneralSecurityException) {
        base.copy(reason = "cannot verify: ${e.message}")
    } catch (e: IllegalArgumentException) {
        base.copy(reason = "malformed: ${e.message}")
    }
}

/** A failed or unsupported entry, reported without verification. */
internal fun unverifiedReport(source: SignatureSource, artifact: String?, reason: String): SignatureReport =
    SignatureReport(source = source, verified = false, reason = reason, artifact = artifact)

private class MaterialVerification(
    private val material: SignatureMaterial,
    private val digest: Digest,
    private val policy: VerificationPolicy,
    private val root: TrustedRoot,
) {
    private val keyBased = policy.publicKey != null

    fun run(base: SignatureReport): SignatureReport {
        val key: PublicKey = policy.publicKey ?: material.certificate?.publicKey
            ?: throw SigstoreException("signed with a key: pass its public key to verify")
        val signature = verifySignatureOver(key)
        val statement = checkBinding()
        val expected = ExpectedEntry(artifactSha256(), signature, material.certificate.takeIf { !keyBased }, key)
        val entries = material.tlogEntries.map { verifyTlogEntry(it, root, expected) }
        if (entries.isEmpty() && policy.requireTransparencyLog) throw SigstoreException("no transparency log entry")
        val integrated = entries.firstNotNullOfOrNull { it.integratedTime }
        val timestamps = material.timestamps.map { verifyTimestamp(it, signature, root) }
        val verified = base.copy(
            tlogIndex = entries.firstOrNull()?.logIndex,
            integratedTime = integrated?.toString(),
            timestamp = timestamps.firstOrNull()?.toString(),
        )
        if (!keyBased) {
            val certificate = material.certificate!!
            val times = listOfNotNull(integrated) + timestamps
            if (times.isEmpty()) {
                throw SigstoreException(
                    "no verified signing time (transparency log integration time or RFC 3161 timestamp)",
                )
            }
            times.forEach { verifyFulcioCertificate(certificate, root, it) }
            if (!policy.matches(signerIdentity(certificate))) {
                return verified.copy(
                    reason = "signed by ${verified.identity} (issuer ${verified.issuer}), not the expected identity and issuer",
                )
            }
        }
        return verified.copy(verified = true, statement = statement?.takeIf { material.kind == SignatureKind.ATTESTATION })
    }

    /** Verifies the signature with [key] and returns the signature bytes that verified. */
    private fun verifySignatureOver(key: PublicKey): ByteArray {
        val signature = when (val content = material.content) {
            is SignedContent.Payload -> content.signature.takeIf { verifySignature(key, content.payload, it) }

            is SignedContent.MessageDigest -> {
                if (key !is ECPublicKey) {
                    throw SigstoreException(
                        "message signatures are only supported for ECDSA keys, not ${key.algorithm}",
                    )
                }
                content.signature.takeIf { verifyPrehashed(key, content.digest, it) }
            }

            is SignedContent.Envelope -> {
                val pae = content.envelope.pae()
                content.envelope.signatures.firstOrNull { verifySignature(key, pae, it.signature) }?.signature
            }
        }
        return signature ?: throw SigstoreException(
            if (keyBased) "signature does not verify with the public key" else "signature does not verify with the certificate's key",
        )
    }

    /** Checks that the signed content is about the image and returns the in-toto statement, if any. */
    private fun checkBinding(): JsonObject? = when (val content = material.content) {
        is SignedContent.Payload -> {
            val payload = parseObject(content.payload, "simple signing payload")
            val signed = payload.obj("critical")?.obj("image")?.string("docker-manifest-digest")
                ?: throw SigstoreException("simple signing payload names no image digest")
            if (signed != digest.toString()) throw SigstoreException("signature is for $signed, not $digest")
            null
        }

        is SignedContent.MessageDigest -> {
            if (digest.algorithm != Digest.Algorithm.SHA256 || content.digest.toHexString() != digest.hex) {
                throw SigstoreException("signature is for sha256:${content.digest.toHexString()}, not $digest")
            }
            null
        }

        is SignedContent.Envelope -> {
            val envelope = content.envelope
            if (envelope.payloadType !=
                IN_TOTO_PAYLOAD_TYPE
            ) {
                throw SigstoreException("unsupported DSSE payload type ${envelope.payloadType}")
            }
            val statement = parseObject(envelope.payload, "in-toto statement")
            val subjects = statement.objects("subject").mapNotNull { it.obj("digest")?.string(digest.algorithm.value)?.lowercase() }
            if (digest.hex !in subjects) {
                throw SigstoreException(
                    "in-toto subject ${subjects.joinToString { "${digest.algorithm.value}:$it" }.ifEmpty { "(none)" }} is not $digest",
                )
            }
            statement
        }
    }

    /** The SHA-256 a log entry records for the signed artifact. */
    private fun artifactSha256(): ByteArray = when (val content = material.content) {
        is SignedContent.Payload -> sha256(content.payload)
        is SignedContent.MessageDigest -> content.digest
        is SignedContent.Envelope -> sha256(content.envelope.payload)
    }
}
