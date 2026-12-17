package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.cli.classifyAttestation
import de.cmdjulian.kirc.cli.supplychain.sbom.isSbomPredicateType
import de.cmdjulian.kirc.cli.supplychain.sigstore.Found
import de.cmdjulian.kirc.cli.supplychain.sigstore.SignatureKind
import de.cmdjulian.kirc.cli.supplychain.sigstore.SignatureReport
import de.cmdjulian.kirc.cli.supplychain.sigstore.SignedContent
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreBundle
import de.cmdjulian.kirc.cli.supplychain.sigstore.TrustedRoot
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerificationPolicy
import de.cmdjulian.kirc.cli.supplychain.sigstore.discoverMaterial
import de.cmdjulian.kirc.cli.supplychain.sigstore.verifyMaterial
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.util.Base64

/** The in-toto predicate type annotation of a BuildKit attestation layer (and of attestation referrers). */
internal const val PREDICATE_TYPE_ANNOTATION = "in-toto.io/predicate-type"

/** The referrer annotation naming the predicate type of a Sigstore bundle's DSSE statement. */
internal const val BUNDLE_PREDICATE_TYPE_ANNOTATION = "dev.sigstore.bundle.predicateType"

/** The index entry annotation BuildKit marks its attestation manifests with (`attestation-manifest`). */
internal const val REFERENCE_TYPE_ANNOTATION = "vnd.docker.reference.type"

/** The index entry annotation naming the image manifest a BuildKit attestation manifest describes. */
internal const val REFERENCE_DIGEST_ANNOTATION = "vnd.docker.reference.digest"

/** The SLSA provenance predicate types (`https://slsa.dev/provenance/v0.2`, `https://slsa.dev/provenance/v1`). */
internal const val SLSA_PROVENANCE_PREFIX = "https://slsa.dev/provenance/"

/** What kind of attestation to find. */
internal enum class AttestationKind(val label: String, private val classification: String) {
    SBOM("SBOM", "sbom") {
        override fun matchesPredicate(predicateType: String): Boolean = isSbomPredicateType(predicateType)
    },
    PROVENANCE("SLSA provenance", "provenance") {
        override fun matchesPredicate(predicateType: String): Boolean = predicateType.startsWith(SLSA_PROVENANCE_PREFIX)
    },
    ;

    /** Whether an in-toto statement of [predicateType] is of this kind. */
    abstract fun matchesPredicate(predicateType: String): Boolean

    /** Whether an entry described by these types (any may be null) may be of this kind. */
    fun matches(predicateType: String?, mediaType: String?, artifactType: String?): Boolean =
        predicateType?.let(::matchesPredicate) == true || classifyAttestation(predicateType, mediaType, artifactType) == classification
}

/** Where an attestation was found. */
internal enum class AttestationOrigin(val id: String) {
    /** An attestation manifest of the image index, as BuildKit writes them (`--attest`, `--sbom`, `--provenance`). */
    BUILDKIT("buildkit-attestation"),

    /** An OCI 1.1 referrer of the image. */
    REFERRER("referrer"),

    /** A cosign attestation (`sha256-<hex>.att` tag or Sigstore bundle referrer), see [FoundAttestation.verification]. */
    COSIGN("cosign-attestation"),
}

/** Whether a signature vouches for an attestation's content. */
internal enum class AttestationVerification(val id: String) {
    /** Signed, and the signature verifies against the Sigstore trusted root (the signer is not pinned). */
    VERIFIED("verified"),

    /** Not signed: a BuildKit attestation (bound to the image index by digest) or a plain OCI referrer. */
    UNSIGNED("unsigned"),

    /** Signed, but the signature does not verify: the content is not vouched for. */
    UNVERIFIED("unverified"),
}

/**
 * An attestation of the image: [document] is what was read (an in-toto statement, a DSSE envelope or a plain SBOM
 * document), [description] says where it came from in one line, [verification] whether a signature vouches for it and
 * [problem] why the signature of an [AttestationVerification.UNVERIFIED] one does not verify.
 */
internal class FoundAttestation(
    val origin: AttestationOrigin,
    val description: String,
    val predicateType: String?,
    val document: JsonObject,
    val verification: AttestationVerification = AttestationVerification.UNSIGNED,
    val problem: String? = null,
) {
    /** The warning to show with what was read from this attestation, `null` unless its signature does not verify. */
    val warning: String?
        get() = problem?.takeIf { verification == AttestationVerification.UNVERIFIED }?.let {
            "the signature of this attestation does not verify ($it): its content is not vouched for"
        }
}

private val attestationJson = Json { ignoreUnknownKeys = true }

/**
 * The attestations of [kind] of [image], lazily and in this order: the BuildKit attestation manifests of the index that
 * refer to the selected platform's manifest (bound to the index by digest), then for registry images the signed
 * attestations (cosign's `.att` tag and Sigstore bundle referrers) of that manifest and of the index whose signature
 * verifies, the unsigned OCI referrers, and last the signed attestations whose signature does not verify
 * ([AttestationVerification.UNVERIFIED], with a [FoundAttestation.warning]). Entries that cannot be read are skipped
 * with a line in [notes]; registry failures of the referrers and cosign lookups too, as those are optional.
 */
internal fun findAttestations(image: OpenedImage, kind: AttestationKind, notes: MutableList<String>): Sequence<FoundAttestation> =
    sequence {
        yieldAll(buildKitAttestations(image, kind, notes))
        if (image.registry != null) {
            val unverified = ArrayList<FoundAttestation>()
            yieldAll(signedAttestations(image, kind, notes, unverified))
            yieldAll(referrerAttestations(image, kind, notes))
            // read only when nothing above was taken: signed, but nothing vouches for the content
            yieldAll(unverified)
        }
    }

/**
 * The digests attestations of [kind] may name as their subject: the selected manifest, then the index (if any). An SBOM
 * attached to a multi-platform index may describe any of its platforms, so for SBOMs only the platform's own manifest
 * counts there (an SBOM is then generated rather than another platform's packages scanned).
 */
private fun subjects(image: OpenedImage, kind: AttestationKind): List<Digest> = if (kind == AttestationKind.SBOM && image.index != null) {
    listOf(image.manifestDescriptor.digest)
} else {
    listOf(image.manifestDescriptor.digest, image.root.digest).distinct()
}

private fun buildKitAttestations(image: OpenedImage, kind: AttestationKind, notes: MutableList<String>): Sequence<FoundAttestation> =
    sequence {
        val entries = image.index?.manifests.orEmpty().filter { entry ->
            entry.annotations[REFERENCE_TYPE_ANNOTATION] == "attestation-manifest" &&
                entry.annotations[REFERENCE_DIGEST_ANNOTATION] == image.manifestDescriptor.digest.toString()
        }
        for (entry in entries) {
            val manifest = readOrNote(notes, "BuildKit attestation manifest ${entry.digest}") {
                ImageManifest.parse(image.manifestBytes(entry))
            } ?: continue
            for (layer in manifest.layers) {
                val predicateType = layer.annotations[PREDICATE_TYPE_ANNOTATION]
                if (!kind.matches(predicateType, layer.mediaType, manifest.artifactType)) continue
                val document = readOrNote(notes, "BuildKit attestation ${layer.digest}") { parseJson(image.readBlob(layer)) } ?: continue
                yield(
                    FoundAttestation(
                        AttestationOrigin.BUILDKIT,
                        "BuildKit attestation ${layer.digest}" + predicateType?.let { " ($it)" }.orEmpty(),
                        predicateType,
                        document,
                    ),
                )
            }
        }
    }

private fun referrerAttestations(image: OpenedImage, kind: AttestationKind, notes: MutableList<String>): Sequence<FoundAttestation> =
    sequence {
        val registry = image.registry ?: return@sequence
        val repository = registry.reference.repositoryRef
        val seen = HashSet<Digest>()
        for (subject in subjects(image, kind)) {
            val referrers = readOrNote(notes, "the referrers of $subject") { registry.client.referrers(repository, subject) } ?: continue
            for (referrer in referrers) {
                if (!seen.add(referrer.digest)) continue
                // a Sigstore bundle is a signed attestation: used only through signedAttestations, verified
                if (SigstoreBundle.isBundle(referrer.artifactType)) continue
                val predicateType = referrer.predicateType()
                if (!kind.matches(predicateType, referrer.mediaType, referrer.artifactType)) continue
                val found = readOrNote(notes, "referrer ${referrer.digest}") {
                    val manifest = registry.client.manifest(repository.withDigest(referrer.digest)).parsed as? ImageManifest
                    val layer =
                        manifest?.layers?.firstOrNull { kind.matches(it.annotations[PREDICATE_TYPE_ANNOTATION], it.mediaType, null) }
                            ?: manifest?.layers?.singleOrNull()
                            ?: throw IOException("it has no attestation layer")
                    val bytes =
                        registry.client.blob(repository, layer).use { readCapped(it.readNBytes(MAX_METADATA_BLOB_BYTES + 1)) }
                    val document = parseJson(bytes)
                    FoundAttestation(
                        AttestationOrigin.REFERRER,
                        "referrer ${referrer.digest}" + (referrer.artifactType ?: predicateType)?.let { " ($it)" }.orEmpty() +
                            " of $subject",
                        predicateType ?: statementOf(document)?.string("predicateType"),
                        document,
                    )
                } ?: continue
                yield(found)
            }
        }
    }

/**
 * The signed attestations of [kind] whose signature verifies (any signer: the trusted root, not a pinned identity);
 * those whose signature does not verify are added to [unverified] instead, with the reason.
 */
private fun signedAttestations(
    image: OpenedImage,
    kind: AttestationKind,
    notes: MutableList<String>,
    unverified: MutableList<FoundAttestation>,
): Sequence<FoundAttestation> = sequence {
    val registry = image.registry ?: return@sequence
    val repository = registry.reference.repositoryRef
    for (subject in subjects(image, kind)) {
        val found = readOrNote(notes, "the cosign attestations of $subject") { discoverMaterial(registry.client, repository, subject) }
            ?: continue
        val materials = found.filterIsInstance<Found.Material>().map { it.material }
            .filter { it.kind == SignatureKind.ATTESTATION && it.predicateType?.let(kind::matchesPredicate) == true }
        found.filterIsInstance<Found.Unreadable>().filter { it.kind == SignatureKind.ATTESTATION }.forEach {
            notes += "cosign attestation ${it.artifact ?: subject} of $subject could not be read: ${it.reason}"
        }
        for (material in materials) {
            val report = verifyMaterial(material, subject, VerificationPolicy.discover(), TrustedRoot.embedded())
            val where = "cosign attestation ${material.artifact} (${material.predicateType})${signer(report)}"
            if (report.verified && report.statement != null) {
                val verified = FoundAttestation(
                    AttestationOrigin.COSIGN,
                    "$where, verified",
                    report.predicateType,
                    report.statement,
                    AttestationVerification.VERIFIED,
                )
                yield(verified)
                continue
            }
            val statement = (material.content as? SignedContent.Envelope)?.let {
                runCatching { parseJson(it.envelope.payload) }.getOrNull()
            } ?: continue
            val reason = report.reason ?: "the signature does not verify"
            notes += "$where of $subject does not verify: $reason"
            unverified += FoundAttestation(
                AttestationOrigin.COSIGN,
                "$where, NOT verified",
                material.predicateType,
                statement,
                AttestationVerification.UNVERIFIED,
                reason,
            )
        }
    }
}

private fun signer(report: SignatureReport): String =
    report.identity?.let { " signed by $it" } ?: report.keyFingerprint?.let { " signed with key $it" }.orEmpty()

private fun Descriptor.predicateType(): String? = annotations[PREDICATE_TYPE_ANNOTATION] ?: annotations[BUNDLE_PREDICATE_TYPE_ANNOTATION]

private fun readCapped(bytes: ByteArray): ByteArray {
    if (bytes.size > MAX_METADATA_BLOB_BYTES) throw IOException("it is larger than $MAX_METADATA_BLOB_BYTES bytes")
    return bytes
}

private fun parseJson(bytes: ByteArray): JsonObject = try {
    attestationJson.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: throw IOException("it is no JSON object")
} catch (e: SerializationException) {
    throw IOException("it is no JSON: ${e.message}", e)
}

/** Runs [read]; an expected failure becomes a line of [notes] naming [what], and null. */
private inline fun <T> readOrNote(notes: MutableList<String>, what: String, read: () -> T): T? = try {
    read()
} catch (e: KircException) {
    notes += "$what could not be read: ${e.message}"
    null
} catch (e: IOException) {
    notes += "$what could not be read: ${e.message}"
    null
} catch (e: IllegalArgumentException) {
    notes += "$what could not be read: ${e.message}"
    null
}

/**
 * The in-toto statement of [document]: the document itself, the payload of a DSSE envelope, or that of a Sigstore
 * bundle's `dsseEnvelope`; null when it holds none.
 */
internal fun statementOf(document: JsonObject): JsonObject? {
    (document["dsseEnvelope"] as? JsonObject)?.let { return statementOf(it) }
    val payload = document.string("payload")
    if (payload != null && document.string("payloadType") != null) {
        val decoded = try {
            Base64.getDecoder().decode(payload)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val inner = try {
            attestationJson.parseToJsonElement(decoded.decodeToString()) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
        return inner?.let(::statementOf)
    }
    return document.takeIf { it.string("predicateType") != null && it["predicate"] != null }
}

/** The string [key] of this object, null when absent or no string. */
internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The sigstore bundle wrapper removed: the DSSE envelope of a bundle, else [document] itself. */
internal fun unwrapBundle(document: JsonObject): JsonObject = document["dsseEnvelope"] as? JsonObject ?: document
