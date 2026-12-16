package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** The largest signature, attestation or bundle blob read (an SBOM attestation can be large). */
internal const val MAX_SIGNATURE_BLOB_SIZE: Long = 64L * 1024 * 1024

/** The referrer manifest annotation naming the predicate type of a bundle's DSSE statement. */
private const val BUNDLE_PREDICATE_TYPE = "dev.sigstore.bundle.predicateType"

/**
 * Answers in one call whether the image [digest] in [repository] is signed and verified ([VerifyReport.status]):
 * discovers its signatures and attestations and verifies them against [policy] and [trustedRoot]. Without a key or
 * identity ([VerificationPolicy.discover], the default) every signature is checked cryptographically and the report
 * names the signer but says the identity was not pinned. Found are cosign's `sha256-<hex>.sig` and `.att` tags (a
 * missing tag is no error) and the Sigstore bundles attached to the digest as OCI referrers (with the referrers tag
 * fallback of registries without the referrers API).
 *
 * A signature that does not verify or cannot be read is reported, never thrown; registry and network failures
 * propagate as kirc exceptions.
 */
internal fun verifyImage(
    client: RegistryClient,
    repository: RepositoryRef,
    digest: Digest,
    policy: VerificationPolicy = VerificationPolicy.discover(),
    trustedRoot: TrustedRoot = TrustedRoot.embedded(),
): VerifyReport {
    val (signatures, attestations) = discoverMaterial(client, repository, digest).map { found ->
        when (found) {
            is Found.Material -> found.material.kind to verifyMaterial(found.material, digest, policy, trustedRoot)
            is Found.Unreadable -> found.kind to unverifiedReport(found.source, found.artifact, found.reason)
        }
    }.partition { it.first == SignatureKind.SIGNATURE }
    return VerifyReport.of("$repository@$digest", signatures.map { it.second }, attestations.map { it.second }, policy.isPinned)
}

/** [verifyImage] on [client]'s blocking client, run on [context] (default [Dispatchers.IO]). */
@Suppress("LongParameterList") // the blocking variant's parameters and the dispatcher
internal suspend fun verifyImage(
    client: SuspendingRegistryClient,
    repository: RepositoryRef,
    digest: Digest,
    policy: VerificationPolicy = VerificationPolicy.discover(),
    trustedRoot: TrustedRoot = TrustedRoot.embedded(),
    context: CoroutineContext = Dispatchers.IO,
): VerifyReport = withContext(context) { verifyImage(client.blocking, repository, digest, policy, trustedRoot) }

/** A discovered signature or attestation: its material, or why it could not be read. */
internal sealed interface Found {
    /** A readable signature or attestation. */
    class Material(val material: SignatureMaterial) : Found

    /** An entry that could not be read (unsupported format, malformed, too large). */
    class Unreadable(val kind: SignatureKind, val source: SignatureSource, val artifact: String?, val reason: String) : Found
}

/** The signatures and attestations of [digest] in [repository], read but not verified. */
internal fun discoverMaterial(client: RegistryClient, repository: RepositoryRef, digest: Digest): List<Found> {
    val found = mutableListOf<Found>()
    for ((suffix, kind) in listOf(".sig" to SignatureKind.SIGNATURE, ".att" to SignatureKind.ATTESTATION)) {
        val tag = Tag("${digest.algorithm.value}-${digest.hex}$suffix")
        val manifest = manifestOrNull(client, repository, tag) ?: continue
        val image = manifest.parsedImageManifest()
        if (image == null) {
            found += Found.Unreadable(kind, SignatureSource.COSIGN_TAG, manifest.digest.toString(), "tag $tag is not an image manifest")
            continue
        }
        image.layers.forEach { layer ->
            found += readEntry(kind, SignatureSource.COSIGN_TAG, layer.digest.toString()) {
                cosignLayerMaterial(kind, layer, readBlob(client, repository, layer))
            }
        }
    }
    client.referrers(repository, digest).filter { SigstoreBundle.isBundle(it.artifactType) }.forEach { referrer ->
        val artifact = referrer.digest.toString()
        found += try {
            val image = client.manifest(repository.withDigest(referrer.digest)).parsedImageManifest()
            val predicateType = referrer.annotations[BUNDLE_PREDICATE_TYPE] ?: image?.annotations?.get(BUNDLE_PREDICATE_TYPE)
            val kind = if (predicateType == null ||
                predicateType == COSIGN_SIGN_PREDICATE
            ) {
                SignatureKind.SIGNATURE
            } else {
                SignatureKind.ATTESTATION
            }
            val layer = image?.layers?.firstOrNull { SigstoreBundle.isBundle(it.mediaType) } ?: image?.layers?.singleOrNull()
            if (layer == null) {
                Found.Unreadable(kind, SignatureSource.REFERRER_BUNDLE, artifact, "referrer has no bundle layer")
            } else {
                readEntry(kind, SignatureSource.REFERRER_BUNDLE, artifact) { bundleMaterial(readBlob(client, repository, layer), artifact) }
            }
        } catch (e: InvalidManifestException) {
            Found.Unreadable(
                SignatureKind.SIGNATURE,
                SignatureSource.REFERRER_BUNDLE,
                artifact,
                "malformed referrer manifest: ${e.message}",
            )
        }
    }
    return found
}

private fun manifestOrNull(client: RegistryClient, repository: RepositoryRef, tag: Tag): ManifestResponse? = try {
    client.manifest(repository.withTag(tag))
} catch (_: NotFoundException) {
    null
}

private fun ManifestResponse.parsedImageManifest(): ImageManifest? = runCatching { parsed as? ImageManifest }.getOrNull()

private inline fun readEntry(kind: SignatureKind, source: SignatureSource, artifact: String, read: () -> SignatureMaterial): Found = try {
    Found.Material(read())
} catch (e: SigstoreException) {
    Found.Unreadable(kind, source, artifact, e.message ?: "unreadable")
} catch (e: DigestMismatchException) {
    Found.Unreadable(kind, source, artifact, "blob content does not match its digest: ${e.message}")
}

/**
 * The blob of [layer], at most [MAX_SIGNATURE_BLOB_SIZE] bytes and checked against its digest.
 *
 * @throws SigstoreException if it is too large or its content does not match the digest
 */
private fun readBlob(client: RegistryClient, repository: RepositoryRef, layer: Descriptor): ByteArray {
    if (layer.size > MAX_SIGNATURE_BLOB_SIZE) throw SigstoreException("blob ${layer.digest} is too large (${layer.size} bytes)")
    val bytes = client.blob(repository, layer.digest).use { it.readNBytes(MAX_SIGNATURE_BLOB_SIZE.toInt() + 1) }
    if (bytes.size > MAX_SIGNATURE_BLOB_SIZE) throw SigstoreException("blob ${layer.digest} is too large")
    if (Digest.of(bytes, layer.digest.algorithm) != layer.digest) throw SigstoreException("blob content does not match ${layer.digest}")
    return bytes
}
