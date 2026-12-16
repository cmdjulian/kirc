package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.cli.classifyAttestation
import de.cmdjulian.kirc.cli.supplychain.sbom.isSbomPredicateType
import de.cmdjulian.kirc.cli.supplychain.sigstore.verifyImage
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

    /** A cosign attestation (`sha256-<hex>.att` tag or Sigstore bundle), verified. */
    COSIGN("cosign-attestation"),
}

/**
 * An attestation of the image: [document] is what was read (an in-toto statement, a DSSE envelope or a plain SBOM
 * document), [description] says where it came from in one line.
 */
internal class FoundAttestation(
    val origin: AttestationOrigin,
    val description: String,
    val predicateType: String?,
    val document: JsonObject,
)

private val attestationJson = Json { ignoreUnknownKeys = true }

/**
 * The attestations of [kind] of [image], lazily and in this order: the BuildKit attestation manifests of the index that
 * refer to the selected platform's manifest, the OCI referrers of that manifest and of the index (registry images),
 * then the verified cosign attestations of both digests (registry images). Entries that cannot be read are skipped
 * with a line in [notes]; registry failures of the referrers and cosign lookups too, as those are optional.
 */
internal fun findAttestations(image: OpenedImage, kind: AttestationKind, notes: MutableList<String>): Sequence<FoundAttestation> =
    sequence {
        yieldAll(buildKitAttestations(image, kind, notes))
        if (image.registry != null) {
            yieldAll(referrerAttestations(image, kind, notes))
            yieldAll(cosignAttestations(image, kind, notes))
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
                val predicateType = referrer.predicateType()
                if (!kind.matches(predicateType, referrer.mediaType, referrer.artifactType)) continue
                val found = readOrNote(notes, "referrer ${referrer.digest}") {
                    val manifest = registry.client.manifest(repository.withDigest(referrer.digest)).parsed as? ImageManifest
                    val layer =
                        manifest?.layers?.firstOrNull { kind.matches(it.annotations[PREDICATE_TYPE_ANNOTATION], it.mediaType, null) }
                            ?: manifest?.layers?.singleOrNull()
                            ?: throw IOException("it has no attestation layer")
                    val bytes =
                        registry.client.blob(repository, layer.digest).use { readCapped(it.readNBytes(MAX_METADATA_BLOB_BYTES + 1)) }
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

private fun cosignAttestations(image: OpenedImage, kind: AttestationKind, notes: MutableList<String>): Sequence<FoundAttestation> =
    sequence {
        val registry = image.registry ?: return@sequence
        for (subject in subjects(image, kind)) {
            val report = readOrNote(notes, "the cosign attestations of $subject") {
                verifyImage(registry.client, registry.reference.repositoryRef, subject)
            } ?: continue
            val matching = report.attestations.filter { it.predicateType?.let(kind::matchesPredicate) == true }
            val unverified = matching.count { !it.verified }
            if (unverified > 0) notes += "$unverified ${kind.label} cosign attestations of $subject do not verify and were ignored"
            for (attestation in matching) {
                val statement = attestation.statement ?: continue
                if (!attestation.verified) continue
                val signer = attestation.identity?.let { " signed by $it" } ?: attestation.keyFingerprint?.let { " signed with key $it" }
                yield(
                    FoundAttestation(
                        AttestationOrigin.COSIGN,
                        "cosign attestation ${attestation.artifact ?: subject} (${attestation.predicateType})${signer.orEmpty()}, verified",
                        attestation.predicateType,
                        statement,
                    ),
                )
            }
        }
    }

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
