package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.cli.service.plural
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.security.PublicKey

/**
 * What a signature must satisfy to count as verified. Three modes:
 *
 * - Discovery ([discover], no criteria): every signature is checked cryptographically against the trusted root (Fulcio
 *   chain, Rekor entry, signature over the payload bound to the image digest) and verifies whoever signed it; the
 *   report says the identity was not pinned and names the signer.
 * - Key-based ([publicKey], see [loadPublicKey]): every signature must verify with the key, whatever certificate it
 *   carries.
 * - Keyless pinned: the Fulcio certificate must name an identity matching [identity] or [identityRegex] (its subject
 *   alternative name, an email or URI) and an OIDC issuer matching [issuer] or [issuerRegex]. The regexes match
 *   anywhere in the value like cosign's `--certificate-identity-regexp`; anchor them with `^...$`.
 *
 * [requireTransparencyLog] requires a verified Rekor entry; turned off, key-based signatures without one verify, and
 * keyless ones need an RFC 3161 timestamp instead (for the signing time).
 *
 * @throws IllegalArgumentException if a key is combined with identity criteria, or only one of an identity and an
 *   issuer criterion is given (like cosign, keyless pinning needs both)
 */
internal data class VerificationPolicy(
    val publicKey: PublicKey? = null,
    val identity: String? = null,
    val identityRegex: Regex? = null,
    val issuer: String? = null,
    val issuerRegex: Regex? = null,
    val requireTransparencyLog: Boolean = true,
) {
    private val hasIdentity: Boolean get() = identity != null || identityRegex != null
    private val hasIssuer: Boolean get() = issuer != null || issuerRegex != null

    init {
        require(publicKey == null || (!hasIdentity && !hasIssuer)) { "a public key cannot be combined with an identity or issuer" }
        require(hasIdentity == hasIssuer) { "keyless verification needs both an identity and an issuer (exact or regex)" }
    }

    /** Whether the signer is pinned, by a key or by identity and issuer; `false` in discovery mode. */
    val isPinned: Boolean get() = publicKey != null || hasIdentity

    /** Whether [signer] satisfies the identity and issuer criteria (always in discovery mode). */
    fun matches(signer: SignerIdentity): Boolean {
        val id = signer.identity
        val iss = signer.issuer
        val identityOk =
            (identity == null || id == identity) && (identityRegex == null || (id != null && identityRegex.containsMatchIn(id)))
        val issuerOk = (issuer == null || iss == issuer) && (issuerRegex == null || (iss != null && issuerRegex.containsMatchIn(iss)))
        return identityOk && issuerOk
    }

    companion object {
        /** Discovery mode: verify every signature cryptographically without pinning who signed it. */
        fun discover(): VerificationPolicy = VerificationPolicy()
    }
}

/** Whether a found entry signs the image itself or makes a claim about it (an in-toto attestation). */
internal enum class SignatureKind {
    SIGNATURE,
    ATTESTATION,
}

/** Where an entry was found. */
@Serializable
internal enum class SignatureSource {
    /** cosign's tag scheme: `sha256-<hex>.sig` and `sha256-<hex>.att` in the image's repository. */
    @SerialName("cosign-tag")
    COSIGN_TAG,

    /** A Sigstore bundle attached to the image as an OCI referrer. */
    @SerialName("referrer-bundle")
    REFERRER_BUNDLE,
}

/** The overall answer to "is this image signed and verified?". */
@Serializable
internal enum class VerificationStatus {
    /** No signature found (attestations may still be listed). */
    @SerialName("unsigned")
    UNSIGNED,

    /** Signatures found, none verified; the report's `reason` says why. */
    @SerialName("signed-unverified")
    SIGNED_UNVERIFIED,

    /** At least one signature is cryptographically valid, but the signer was not pinned (discovery mode). */
    @SerialName("verified")
    VERIFIED,

    /** At least one signature is valid and matches the pinned key or identity and issuer. */
    @SerialName("verified-identity")
    VERIFIED_IDENTITY,
}

/** Who a Fulcio certificate was issued to: its subject alternative name and the OIDC issuer that vouched for it. */
internal data class SignerIdentity(val identity: String?, val issuer: String?)

/**
 * The CI workflow claims of a Fulcio certificate (GitHub Actions, GitLab CI, ...): the source [repository] (URI), the
 * git [ref] and commit [sha], the [trigger] event, the [workflow] (build config URI or name) and the [run] URL.
 */
@Serializable
internal data class WorkflowInfo(
    val repository: String? = null,
    val ref: String? = null,
    val sha: String? = null,
    val trigger: String? = null,
    val workflow: String? = null,
    val run: String? = null,
)

/**
 * One signature or attestation found for the image. [verified] says whether it is valid and satisfies the policy,
 * [reason] why not. [identity], [issuer] and [workflow] describe the keyless signer from its Fulcio certificate (shown
 * even when not verified), [keyFingerprint] the policy key a key-based signature verified with. [tlogIndex] and
 * [integratedTime] come from a verified Rekor entry, [timestamp] from a verified RFC 3161 timestamp. [statement] is
 * the decoded in-toto statement of a verified attestation. [artifact] is the digest of the layer or bundle manifest
 * the entry was read from.
 */
@Serializable
internal data class SignatureReport(
    val source: SignatureSource,
    val verified: Boolean,
    val reason: String? = null,
    val predicateType: String? = null,
    val identity: String? = null,
    val issuer: String? = null,
    val workflow: WorkflowInfo? = null,
    val keyFingerprint: String? = null,
    val tlogIndex: Long? = null,
    val integratedTime: String? = null,
    val timestamp: String? = null,
    val artifact: String? = null,
    val statement: JsonObject? = null,
)

/**
 * The signatures and attestations of [image] (`repository@digest`). [status] answers whether it is signed and
 * verified, [verified] is true when at least one signature (not attestation) verifies. [identityPinned] is false in
 * discovery mode: a verified signature then proves only that someone with a valid Fulcio certificate or key signed,
 * so callers should pin the identity shown. [reason] says why a signed image is not verified; [summary] says it all
 * in one line.
 */
@Serializable
internal data class VerifyReport(
    val image: String,
    val status: VerificationStatus,
    val verified: Boolean,
    val identityPinned: Boolean,
    val summary: String,
    val reason: String? = null,
    val signatures: List<SignatureReport> = emptyList(),
    val attestations: List<SignatureReport> = emptyList(),
    /** The tagged reference the image was resolved from, e.g. `docker.io/library/alpine:latest`; null for a digest. */
    val reference: String? = null,
) {
    /** The in-toto statements of the verified attestations, only those of [predicateType] if given. */
    fun verifiedStatements(predicateType: String? = null): List<JsonObject> = attestations
        .filter { it.verified && (predicateType == null || it.predicateType == predicateType) }
        .mapNotNull { it.statement }

    /**
     * This report as compact JSON, empty fields left out. The in-toto statements (an SBOM can be large) only with
     * [includeStatements].
     */
    fun toJson(includeStatements: Boolean = false): String {
        val report = if (includeStatements) this else copy(attestations = attestations.map { it.copy(statement = null) })
        return ReportJson.encodeToString(serializer(), report)
    }

    companion object {
        private val ReportJson = Json { explicitNulls = false }

        /** The report of the [signatures] and [attestations] found for [image], verified with a [pinned] signer or not. */
        fun of(image: String, signatures: List<SignatureReport>, attestations: List<SignatureReport>, pinned: Boolean): VerifyReport {
            val verified = signatures.filter { it.verified }
            val status = when {
                signatures.isEmpty() -> VerificationStatus.UNSIGNED
                verified.isEmpty() -> VerificationStatus.SIGNED_UNVERIFIED
                pinned -> VerificationStatus.VERIFIED_IDENTITY
                else -> VerificationStatus.VERIFIED
            }
            val reason = if (status == VerificationStatus.SIGNED_UNVERIFIED) signatures.firstNotNullOfOrNull { it.reason } else null
            val summary = buildString {
                when (status) {
                    VerificationStatus.UNSIGNED -> append("unsigned: no signatures found for $image")

                    VerificationStatus.SIGNED_UNVERIFIED -> append(
                        "signed-unverified: ${plural(signatures.size, "signature")}, none verified: $reason",
                    )

                    VerificationStatus.VERIFIED, VerificationStatus.VERIFIED_IDENTITY -> {
                        append(if (pinned) "verified-identity: " else "verified: ")
                        append(describeSigner(verified.first()))
                        if (verified.size > 1) append(" (${verified.size} of ${signatures.size} signatures verified)")
                        if (!pinned) append("; identity not pinned, pin the identity and issuer (or key) to check who signed")
                    }
                }
                if (attestations.isNotEmpty()) {
                    val types =
                        attestations.joinToString { "${it.predicateType ?: "unknown"} ${if (it.verified) "verified" else "unverified"}" }
                    append("; attestations: $types")
                }
            }
            return VerifyReport(image, status, verified.isNotEmpty(), pinned, summary, reason, signatures, attestations)
        }

        private fun describeSigner(signature: SignatureReport): String = buildString {
            if (signature.keyFingerprint != null) {
                append("signed with key ${signature.keyFingerprint}")
            } else {
                append("signed by ${signature.identity} via ${signature.issuer}")
            }
            if (signature.tlogIndex != null) {
                append(", in Rekor at index ${signature.tlogIndex}")
                signature.integratedTime?.let { append(" ($it)") }
            }
        }
    }
}
