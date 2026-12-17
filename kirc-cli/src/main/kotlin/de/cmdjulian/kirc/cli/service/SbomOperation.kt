package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.imagefs.ImageFsLimitException
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.sbom.PackageSearchResult
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomDocument
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomFormatException
import de.cmdjulian.kirc.cli.supplychain.sbom.findPackages
import de.cmdjulian.kirc.cli.supplychain.sbom.generateSbom
import de.cmdjulian.kirc.cli.supplychain.sbom.parseSbom

/**
 * The SBOM attached to [image] (BuildKit attestation, verified cosign attestation, OCI referrer, then a cosign
 * attestation whose signature does not verify, flagged; see [findAttestations]).
 * [packageName] filters the packages like `findPackages` (exact names first, then partial matches). The packages
 * detected from the layers are [PackagesRequest]'s.
 */
internal data class SbomRequest(
    val image: String,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val packageName: String? = null,
)

/** The packages detected from the layers of [image] (never an attached SBOM), filtered by [packageName] like [SbomRequest]. */
internal data class PackagesRequest(
    val image: String,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val packageName: String? = null,
    /** Detect only the packages one layer's files record, see [selectLayer]; null for the final filesystem. */
    val layer: String? = null,
)

/** The SBOM of an image and where it came from; [search] holds the matches of the request's package filter. */
internal class SbomResult(
    val image: String,
    val platform: String,
    val document: SbomDocument,
    val source: ScanSource,
    val search: PackageSearchResult? = null,
)

/**
 * The SBOM attached to the image of [request].
 *
 * @throws OperationFailedException if no readable SBOM with packages is attached, naming the skipped ones
 */
internal suspend fun imageSbom(request: SbomRequest, progress: OperationProgress = OperationProgress.None): SbomResult {
    val packageName = packageFilter(request.packageName)
    progress.step("Resolving ${displayLocation(request.image)}")
    return openImage(request.image, request.platform, request.access).use { image ->
        val notes = ArrayList<String>()
        val (document, source) = runInterruptibly { attachedSbom(image, notes, progress) }
            ?: throw OperationFailedException(noAttachedSbomMessage(image.name, notes))
        SbomResult(image.name, image.platform, document, source, packageName?.let { findPackages(document, it) })
    }
}

/** The packages detected from the layers of the image of [request], as an SBOM document. */
internal suspend fun imagePackages(request: PackagesRequest, progress: OperationProgress = OperationProgress.None): SbomResult {
    val packageName = packageFilter(request.packageName)
    progress.step("Resolving ${displayLocation(request.image)}")
    return openImage(request.image, request.platform, request.access).use { image ->
        val index = request.layer?.let { selectLayer(image.layers, it) }
        val layers = image.layers(progress).let { all -> index?.let { listOf(all[it]) } ?: all }
        val reason = index?.let { "detected from layer ${it + 1}" } ?: "detected from the layers"
        val (document, source) = runInterruptibly { generatedSbom(image, reason, emptyList(), progress, layers) }
        SbomResult(image.name, image.platform, document, source, packageName?.let { findPackages(document, it) })
    }
}

/** The trimmed package filter [name], `null` without one. */
private fun packageFilter(name: String?): String? {
    val trimmed = name?.trim()
    if (trimmed != null && trimmed.isEmpty()) throw InvalidRequestException("--package must not be empty")
    return trimmed
}

/** The error that [image] has no SBOM attached, with the [notes] on the skipped ones and a pointer to `kirc analyze`. */
internal fun noAttachedSbomMessage(image: String, notes: List<String>): String = buildString {
    append("no SBOM is attached to ").append(image)
    for (note in notes) append("\n  ").append(note)
    append("\nhint: kirc analyze packages ").append(image).append(" lists the packages detected from its layers")
}

/**
 * The SBOM of [image] and its source for a scan: the first attached SBOM that parses and lists packages, else (or with
 * [generate]) one generated from the layers. Attached SBOMs that cannot be read or list no packages are named in the
 * document's notes.
 */
internal fun sbomOf(
    image: OpenedImage,
    generate: Boolean,
    progress: OperationProgress = OperationProgress.None,
): Pair<SbomDocument, ScanSource> {
    val notes = ArrayList<String>()
    if (!generate) attachedSbom(image, notes, progress)?.let { return it }
    return generatedSbom(image, if (generate) "generated on request" else "no attached SBOM found", notes, progress)
}

/**
 * The first SBOM attached to [image] that parses and lists packages, with its source, or `null`. The attached SBOMs
 * that cannot be read or list no packages are added to [notes].
 */
@Suppress("SwallowedException") // the note carries the message; the user needs no stack trace
private fun attachedSbom(image: OpenedImage, notes: MutableList<String>, progress: OperationProgress): Pair<SbomDocument, ScanSource>? {
    progress.step("Looking for an attached SBOM")
    for (found in findAttestations(image, AttestationKind.SBOM, notes)) {
        val document = try {
            parseSbom(unwrapBundle(found.document), found.description)
        } catch (e: SbomFormatException) {
            // the parser's messages start with the description they were given
            val reason = e.message.orEmpty()
            notes += if (reason.startsWith(found.description)) reason else "${found.description} is no SBOM kirc can read: $reason"
            continue
        }
        if (document.packages.isEmpty()) {
            // e.g. the SBOM of an index, which lists its platform images and no packages
            notes += "${found.description} lists no packages, skipped"
            continue
        }
        return document.copy(notes = notes + document.notes) to ScanSource.attached(
            "${found.description}, ${document.format}",
            found.verification.id,
            found.warning,
        )
    }
    return null
}

/** The SBOM generated from the layers of [image]; [reason] says why, [notes] are prepended to the document's. */
@Suppress("SwallowedException") // the service failure carries the message; the user needs no stack trace
private fun generatedSbom(
    image: OpenedImage,
    reason: String,
    notes: List<String>,
    progress: OperationProgress,
    layers: List<LayerSource> = image.layers(progress),
): Pair<SbomDocument, ScanSource> {
    progress.transfer("Detecting packages in")
    val document = try {
        generateSbom(layers, image.name)
    } catch (e: ImageFsLimitException) {
        throw OperationFailedException(e.message ?: "the image has too many layer entries")
    }
    return document.copy(notes = notes + document.notes) to
        ScanSource.generated("${image.name} (${image.platform}), $reason", layers.map { it.digest })
}

/** [document] with only the packages of [search], exact matches first. */
internal fun filteredDocument(document: SbomDocument, search: PackageSearchResult?): SbomDocument =
    if (search == null) document else document.copy(packages = search.exact + search.partial)
