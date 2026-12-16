package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.StepProgress
import de.cmdjulian.kirc.cli.supplychain.imagefs.ImageFsLimitException
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.sbom.PackageSearchResult
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomDocument
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomFormatException
import de.cmdjulian.kirc.cli.supplychain.sbom.findPackages
import de.cmdjulian.kirc.cli.supplychain.sbom.generateSbom
import de.cmdjulian.kirc.cli.supplychain.sbom.parseSbom

/**
 * The SBOM of [image]: an attached one (BuildKit attestation, OCI referrer, verified cosign attestation, in that order)
 * or, without one or with [generate], one generated from the layers. [packageName] filters the packages like
 * `findPackages` (exact names first, then partial matches).
 */
internal data class SbomRequest(
    val image: String,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val generate: Boolean = false,
    val packageName: String? = null,
)

/** The SBOM of an image and where it came from; [search] holds the matches of the request's package filter. */
internal class SbomResult(
    val image: String,
    val platform: String,
    val document: SbomDocument,
    val source: ScanSource,
    val search: PackageSearchResult? = null,
)

/** Finds or generates the SBOM of the image of [request]. */
internal suspend fun imageSbom(request: SbomRequest, progress: StepProgress = StepProgress.None): SbomResult {
    val packageName = request.packageName?.trim()
    if (packageName != null && packageName.isEmpty()) throw InvalidRequestException("--package must not be empty")
    progress.step("Resolving ${request.image}")
    return openImage(request.image, request.platform, request.access).use { image ->
        val (document, source) = runInterruptibly { sbomOf(image, request.generate, progress) }
        SbomResult(image.name, image.platform, document, source, packageName?.let { findPackages(document, it) })
    }
}

/**
 * The SBOM of [image] and its source: the first attached SBOM that parses and lists packages, else (or with
 * [generate]) one generated from the layers. Attached SBOMs that cannot be read or list no packages are named in the
 * document's notes.
 */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
internal fun sbomOf(image: OpenedImage, generate: Boolean, progress: StepProgress = StepProgress.None): Pair<SbomDocument, ScanSource> {
    val notes = ArrayList<String>()
    if (!generate) {
        progress.step("Looking for an attached SBOM")
        for (found in findAttestations(image, AttestationKind.SBOM, notes)) {
            val document = try {
                parseSbom(unwrapBundle(found.document), found.description)
            } catch (e: SbomFormatException) {
                notes += "${found.description} is no SBOM kirc can read: ${e.message}"
                continue
            }
            if (document.packages.isEmpty()) {
                // e.g. the SBOM of an index, which lists its platform images and no packages
                notes += "${found.description} lists no packages, skipped"
                continue
            }
            return document.copy(notes = notes + document.notes) to ScanSource.attached("${found.description}, ${document.format}")
        }
    }
    progress.step("Generating the SBOM from ${image.layers.size} layers")
    val document = try {
        generateSbom(image.layers, image.name)
    } catch (e: ImageFsLimitException) {
        throw OperationFailedException(e.message ?: "the image has too many layer entries")
    }
    val reason = if (generate) "generated on request" else "no attached SBOM found"
    return document.copy(notes = notes + document.notes) to
        ScanSource.generated("${image.name} (${image.platform}), $reason", image.layers.map { it.digest })
}

/** [document] with only the packages of [search], exact matches first. */
internal fun filteredDocument(document: SbomDocument, search: PackageSearchResult?): SbomDocument =
    if (search == null) document else document.copy(packages = search.exact + search.partial)
