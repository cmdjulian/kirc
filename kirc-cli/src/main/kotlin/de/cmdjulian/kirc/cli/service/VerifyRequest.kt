package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.sigstore.TrustedRoot
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerificationPolicy
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerificationStatus
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerifyReport
import de.cmdjulian.kirc.cli.supplychain.sigstore.loadPublicKey
import de.cmdjulian.kirc.cli.supplychain.sigstore.verifyImage
import de.cmdjulian.kirc.model.Digest
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.regex.PatternSyntaxException

/**
 * Verifies the signatures of the registry image [image]. Without criteria every signature is verified
 * cryptographically (discovery); [keyFile] pins a public key, the identity and issuer options (exact or regex, both
 * needed) a keyless signer. [trustedRootFile] replaces the embedded Sigstore public-good trusted root;
 * [ignoreTransparencyLog] accepts signatures without a Rekor entry. Without [platform] the digest the reference names is
 * verified (a tag's index), with it that platform's manifest.
 */
internal data class VerifyRequest(
    val image: String,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val keyFile: Path? = null,
    val identity: String? = null,
    val identityRegexp: String? = null,
    val issuer: String? = null,
    val issuerRegexp: String? = null,
    val trustedRootFile: Path? = null,
    val ignoreTransparencyLog: Boolean = false,
)

/** Whether [report] passes `verify`: a signature verified (with or without a pinned identity). */
internal fun VerifyReport.passes(): Boolean = status == VerificationStatus.VERIFIED || status == VerificationStatus.VERIFIED_IDENTITY

/** The verification policy of [request]; a key or regex that cannot be read is a usage error. */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
internal fun verificationPolicy(request: VerifyRequest): VerificationPolicy {
    val key = request.keyFile?.let { file ->
        val pem = try {
            Files.readString(file)
        } catch (_: NoSuchFileException) {
            throw InvalidRequestException("key file not found: $file")
        }
        try {
            loadPublicKey(pem)
        } catch (e: IllegalArgumentException) {
            throw InvalidRequestException("cannot read the public key $file: ${e.message}")
        }
    }
    return try {
        VerificationPolicy(
            publicKey = key,
            identity = request.identity?.takeIf { it.isNotEmpty() },
            identityRegex = request.identityRegexp?.takeIf { it.isNotEmpty() }?.let(::Regex),
            issuer = request.issuer?.takeIf { it.isNotEmpty() },
            issuerRegex = request.issuerRegexp?.takeIf { it.isNotEmpty() }?.let(::Regex),
            requireTransparencyLog = !request.ignoreTransparencyLog,
        )
    } catch (e: PatternSyntaxException) {
        throw InvalidRequestException("invalid regular expression '${e.pattern}': ${e.description}")
    } catch (e: IllegalArgumentException) {
        throw InvalidRequestException(e.message ?: "invalid verification criteria")
    }
}

/** The trusted root of [file], the embedded Sigstore public-good root for null. */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
internal fun trustedRoot(file: Path?): TrustedRoot {
    if (file == null) return TrustedRoot.embedded()
    val json = try {
        Files.readString(file)
    } catch (_: NoSuchFileException) {
        throw InvalidRequestException("trusted root file not found: $file")
    }
    return try {
        TrustedRoot.parse(json)
    } catch (e: IllegalArgumentException) {
        throw InvalidRequestException("cannot read the trusted root $file: ${e.message}")
    }
}

/** Verifies the image of [request]. */
internal suspend fun verifyImageSignatures(request: VerifyRequest, progress: OperationProgress = OperationProgress.None): VerifyReport {
    val policy = verificationPolicy(request)
    val root = trustedRoot(request.trustedRootFile)
    val selected = request.platform?.let(::parsePlatform)
    val location = parseImageLocation(request.image)
    val reference = (location as? ImageLocation.RegistryRefLoc)?.reference ?: throw InvalidRequestException(
        "verify needs a registry image: signatures and attestations live in the registry, next to the image " +
            "(an archive, oci: layout or the Docker daemon has none)",
    )
    progress.step("Resolving ${request.image}")
    return createClient(request.access, listOf(reference.registry)).use { client ->
        val named = reference.digest
        val digest: Digest = when {
            selected != null -> client.images().resolve(reference, selected).manifestDigest
            named != null -> named
            else -> client.headManifest(reference)?.digest ?: client.manifest(reference).digest
        }
        progress.step("Verifying the signatures and attestations")
        val report = runInterruptibly { verifyImage(client.blocking, reference.repositoryRef, digest, policy, root) }
        val tag = reference.tag
        if (tag == null) report else report.copy(reference = "${reference.repositoryRef}:${tag.value}")
    }
}
