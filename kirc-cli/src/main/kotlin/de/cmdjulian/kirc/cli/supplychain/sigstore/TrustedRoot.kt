package de.cmdjulian.kirc.cli.supplychain.sigstore

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.format.DateTimeParseException

/** A time window of a trusted root entry; an open end has no bound. */
internal data class ValidFor(val start: Instant?, val end: Instant?) {
    /** Whether [time] lies in the window. */
    operator fun contains(time: Instant): Boolean = (start == null || !time.isBefore(start)) && (end == null || !time.isAfter(end))
}

/** A transparency log (Rekor) of a trusted root: its [logId] (SHA-256 of its DER public key) and [key]. */
internal class TransparencyLog(val baseUrl: String, val logId: ByteArray, val key: PublicKey, val validFor: ValidFor)

/**
 * A certificate authority (Fulcio) or timestamp authority of a trusted root: its [chain] from the issuing certificate
 * (or the TSA's signing certificate) up to the self-signed root.
 */
internal class CertificateAuthority(val uri: String, val chain: List<X509Certificate>, val validFor: ValidFor) {
    /** The self-signed root: the trust anchor. */
    val root: X509Certificate get() = chain.last()

    /** The certificates below the root. */
    val intermediates: List<X509Certificate> get() = chain.dropLast(1)
}

/**
 * The Sigstore trust material verification checks against: the Fulcio certificate authorities, the Rekor transparency
 * logs and the timestamp authorities, each with its validity window. The format is Sigstore's `trusted_root.json`
 * (`application/vnd.dev.sigstore.trustedroot+json;version=0.1`, protobuf JSON); CT logs are read but not used (signed
 * certificate timestamps are not checked).
 */
internal class TrustedRoot private constructor(
    val transparencyLogs: List<TransparencyLog>,
    val certificateAuthorities: List<CertificateAuthority>,
    val timestampAuthorities: List<CertificateAuthority>,
) {
    /** The transparency log with [logId], or `null` if the root does not know it. */
    fun transparencyLog(logId: ByteArray): TransparencyLog? = transparencyLogs.firstOrNull { it.logId.contentEquals(logId) }

    companion object {
        /**
         * The resource of the Sigstore public-good trusted root. Source: the `trusted_root.json` target of the
         * Sigstore TUF repository (https://tuf-repo-cdn.sigstore.dev/, targets.json version 14, the same file as
         * https://github.com/sigstore/root-signing/blob/main/targets/trusted_root.json), fetched 2026-12-16, 6787
         * bytes, SHA-256 `6494e21ea73fa7ee769f85f57d5a3e6a08725eae1e38c755fc3517c9e6bc0b66` (checked by
         * TrustedRootTest). Update it from the TUF repository when Sigstore rotates keys.
         */
        const val EMBEDDED_RESOURCE: String = "/sigstore/trusted_root.json"

        /** The SHA-256 of the embedded trusted root, see [EMBEDDED_RESOURCE]. */
        const val EMBEDDED_SHA256: String = "6494e21ea73fa7ee769f85f57d5a3e6a08725eae1e38c755fc3517c9e6bc0b66"

        private val embedded: TrustedRoot by lazy {
            val stream = TrustedRoot::class.java.getResourceAsStream(EMBEDDED_RESOURCE) ?: error("missing $EMBEDDED_RESOURCE resource")
            parse(stream.use { String(it.readAllBytes(), Charsets.UTF_8) })
        }

        /** The Sigstore public-good trusted root built into the CLI, see [EMBEDDED_RESOURCE]. */
        fun embedded(): TrustedRoot = embedded

        /**
         * Parses a Sigstore `trusted_root.json`. Entries with keys or certificates this verifier cannot read are left
         * out.
         *
         * @throws IllegalArgumentException if [json] is not a trusted root
         */
        fun parse(json: String): TrustedRoot {
            val root = try {
                Json.parseToJsonElement(json) as? JsonObject
            } catch (e: SerializationException) {
                throw IllegalArgumentException("invalid trusted root: ${e.message}", e)
            } ?: throw IllegalArgumentException("invalid trusted root: not a JSON object")
            val mediaType = root.string("mediaType")
            require(mediaType == null || mediaType.startsWith("application/vnd.dev.sigstore.trustedroot")) {
                "not a Sigstore trusted root (mediaType $mediaType)"
            }
            val logs = root.objects("tlogs").mapNotNull(::transparencyLog)
            val authorities = root.objects("certificateAuthorities").mapNotNull(::authority)
            val timestamps = root.objects("timestampAuthorities").mapNotNull(::authority)
            require(logs.isNotEmpty() || authorities.isNotEmpty() || timestamps.isNotEmpty()) { "the trusted root has no usable entries" }
            return TrustedRoot(logs, authorities, timestamps)
        }

        private fun transparencyLog(entry: JsonObject): TransparencyLog? {
            val publicKey = entry.obj("publicKey") ?: return null
            val raw = publicKey.string("rawBytes") ?: return null
            val logId = entry.obj("logId")?.string("keyId") ?: return null
            val key = try {
                publicKeyFromSpki(decodeBase64(raw))
            } catch (_: IllegalArgumentException) {
                return null
            }
            return TransparencyLog(entry.string("baseUrl").orEmpty(), decodeBase64(logId), key, validFor(publicKey.obj("validFor")))
        }

        private fun authority(entry: JsonObject): CertificateAuthority? {
            val certificates = entry.obj("certChain")?.objects("certificates").orEmpty()
            val chain = try {
                certificates.mapNotNull { it.string("rawBytes") }.map { parseCertificate(decodeBase64(it)) }
            } catch (_: CertificateException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (chain.isEmpty()) return null
            return CertificateAuthority(entry.string("uri").orEmpty(), chain, validFor(entry.obj("validFor")))
        }

        private fun validFor(window: JsonObject?): ValidFor =
            ValidFor(window?.string("start")?.let(::instant), window?.string("end")?.let(::instant))

        private fun instant(text: String): Instant = try {
            Instant.parse(text)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("invalid time '$text' in the trusted root", e)
        }
    }
}
