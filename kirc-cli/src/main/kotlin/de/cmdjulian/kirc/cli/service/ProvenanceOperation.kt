package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.supplychain.sbom.Purl
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.IOException

/**
 * The SLSA provenance of [image] (BuildKit attestation, verified cosign attestation, OCI referrer, then a cosign
 * attestation whose signature does not verify, flagged; see [findAttestations]), summarized. With [checkBase] every base image of the materials is looked up: does its tag still point to the digest
 * the image was built from?
 */
internal data class ProvenanceRequest(
    val image: String,
    val platform: String? = null,
    val access: RegistryAccess = RegistryAccess(),
    val checkBase: Boolean = true,
)

/** Whether the tag of a base image still points to the digest the image was built from. */
@Serializable
internal data class BaseImageCheck(
    /**
     * `current` (same digest), `updated` (the tag moved), `missing` (the tag is gone), `pinned` (referenced by digest) or
     * `unknown` (no digest recorded, or the lookup failed).
     */
    val status: String,
    /** The digest the tag points to now, when it moved. */
    val currentDigest: String? = null,
    val message: String? = null,
)

/** A material (resolved dependency) of the build: a base image, a git repository, a file. */
@Serializable
internal data class ProvenanceMaterial(
    val uri: String,
    /** The digest as `algorithm:hex` (sha256 preferred). */
    val digest: String? = null,
    /** The image reference of a `pkg:docker` material, e.g. `alpine:3.20`. */
    val image: String? = null,
    val baseImage: BaseImageCheck? = null,
)

/** The essentials of an SLSA provenance (v0.2 or v1). */
@Serializable
internal data class ProvenanceSummary(
    val image: String,
    val platform: String,
    /** `buildkit-attestation`, `referrer` or `cosign-attestation`. */
    val origin: String,
    /** Where the provenance was found, in one line. */
    val source: String,
    /**
     * Whether a signature vouches for the provenance: `verified` (a cosign attestation whose signature verifies, the
     * signer not pinned), `unsigned` (BuildKit attestation or OCI referrer) or `unverified` (signed, but the signature
     * does not verify: see [warning]).
     */
    val verification: String = "",
    /** Set when the provenance is taken from an attestation whose signature does not verify. */
    val warning: String? = null,
    val predicateType: String,
    val builderId: String? = null,
    val buildType: String? = null,
    /** The repository the build config came from (a git URL). */
    val sourceRepository: String? = null,
    val sourceRef: String? = null,
    val sourceCommit: String? = null,
    /** The build file (Dockerfile path) or workflow the build ran. */
    val entryPoint: String? = null,
    val frontend: String? = null,
    val target: String? = null,
    /** The build arguments (`--build-arg`), as recorded: secrets passed as build args show up here. */
    val buildArgs: Map<String, String> = emptyMap(),
    val materials: List<ProvenanceMaterial> = emptyList(),
    val startedOn: String? = null,
    val finishedOn: String? = null,
    val reproducible: Boolean? = null,
    val invocationId: String? = null,
    val notes: List<String> = emptyList(),
)

/** Finds and summarizes the provenance of the image of [request]. */
internal suspend fun imageProvenance(request: ProvenanceRequest, progress: OperationProgress = OperationProgress.None): ProvenanceSummary {
    progress.step("Resolving ${request.image}")
    val summary = openImage(request.image, request.platform, request.access).use { image ->
        progress.step("Looking for a provenance attestation")
        runInterruptibly { provenanceOf(image) }
    }
    if (!request.checkBase) return summary
    val bases = summary.materials.mapNotNull { material -> material.image?.let(ImageReference::parseOrNull) }
    if (bases.isEmpty()) return summary
    progress.step(if (bases.size == 1) "Checking the base image" else "Checking ${bases.size} base images")
    return createClient(request.access, bases.map { it.registry }.distinct()).use { client ->
        runInterruptibly {
            summary.copy(materials = summary.materials.map { material -> checkBaseImage(client.blocking, material) })
        }
    }
}

/** The provenance of [image], see [ProvenanceRequest]. */
internal fun provenanceOf(image: OpenedImage): ProvenanceSummary {
    val notes = ArrayList<String>()
    for (found in findAttestations(image, AttestationKind.PROVENANCE, notes)) {
        val statement = statementOf(found.document)
        val predicateType = statement?.string("predicateType")
        val predicate = statement?.get("predicate") as? JsonObject
        if (predicateType == null || predicate == null || !AttestationKind.PROVENANCE.matchesPredicate(predicateType)) {
            notes += "${found.description} holds no SLSA provenance statement"
            continue
        }
        val summary = summarizeProvenance(predicateType, predicate)
        return summary.copy(
            image = image.name,
            platform = image.platform,
            origin = found.origin.id,
            source = found.description,
            verification = found.verification.id,
            warning = found.warning,
            notes = notes + summary.notes,
        )
    }
    val hint = if (image.registry == null) {
        "\nhint: provenance is attached as a BuildKit attestation (docker buildx build --provenance=true); " +
            "archives and the Docker daemon usually drop it"
    } else {
        "\nhint: build with 'docker buildx build --provenance=mode=max' or attach one with 'cosign attest --type slsaprovenance1'"
    }
    val details = if (notes.isEmpty()) "" else " (${notes.joinToString("; ")})"
    throw OperationFailedException("${image.name} has no SLSA provenance$details$hint")
}

/** The essentials of an SLSA [predicate] of [predicateType] (v0.1/v0.2 or v1), without the image fields. */
internal fun summarizeProvenance(predicateType: String, predicate: JsonObject): ProvenanceSummary =
    if (predicateType.removePrefix(SLSA_PROVENANCE_PREFIX).startsWith("v0")) {
        summarizeV02(predicateType, predicate)
    } else {
        summarizeV1(predicateType, predicate)
    }

private fun summarizeV02(predicateType: String, predicate: JsonObject): ProvenanceSummary {
    val invocation = predicate.obj("invocation")
    val configSource = invocation?.obj("configSource")
    val parameters = invocation?.obj("parameters")
    val metadata = predicate.obj("metadata")
    val vcs = metadata?.obj(BUILDKIT_METADATA)?.obj("vcs")
    val (repository, ref) = splitGitUri(configSource?.string("uri") ?: vcs?.string("source"))
    val args = parameters?.obj("args")
    return ProvenanceSummary(
        image = "",
        platform = "",
        origin = "",
        source = "",
        predicateType = predicateType,
        builderId = predicate.obj("builder")?.string("id")?.takeIf { it.isNotEmpty() },
        buildType = predicate.string("buildType"),
        sourceRepository = repository,
        sourceRef = ref,
        sourceCommit = configSource?.obj("digest")?.let(::commitOf) ?: vcs?.string("revision"),
        entryPoint = configSource?.string("entryPoint"),
        frontend = parameters?.string("frontend"),
        target = args?.string("target"),
        buildArgs = buildArgs(args),
        materials = predicate.array("materials").mapNotNull { (it as? JsonObject)?.let(::material) },
        startedOn = metadata?.string("buildStartedOn"),
        finishedOn = metadata?.string("buildFinishedOn"),
        reproducible = metadata?.boolean("reproducible"),
        invocationId = metadata?.string("buildInvocationId") ?: metadata?.string("buildInvocationID"),
    )
}

private fun summarizeV1(predicateType: String, predicate: JsonObject): ProvenanceSummary {
    val definition = predicate.obj("buildDefinition")
    val external = definition?.obj("externalParameters")
    val configSource = external?.obj("configSource")
    val request = external?.obj("request")
    val workflow = external?.obj("workflow")
    val run = predicate.obj("runDetails")
    val metadata = run?.obj("metadata")
    val vcs = (metadata?.obj("buildkit_metadata") ?: metadata?.obj(BUILDKIT_METADATA))?.obj("vcs")
    val (repository, ref) = splitGitUri(configSource?.string("uri") ?: workflow?.string("repository") ?: vcs?.string("source"))
    val args = request?.obj("args")
    val dependencies = definition?.array("resolvedDependencies").orEmpty().mapNotNull { (it as? JsonObject)?.let(::material) }
    return ProvenanceSummary(
        image = "",
        platform = "",
        origin = "",
        source = "",
        predicateType = predicateType,
        builderId = run?.obj("builder")?.string("id")?.takeIf { it.isNotEmpty() },
        buildType = definition?.string("buildType"),
        sourceRepository = repository,
        sourceRef = ref ?: workflow?.string("ref"),
        sourceCommit = configSource?.obj("digest")?.let(::commitOf)
            ?: vcs?.string("revision")
            ?: dependencies.firstOrNull { it.uri.startsWith("git+") }?.digest?.substringAfter(':'),
        entryPoint = configSource?.string("path") ?: configSource?.string("entryPoint") ?: workflow?.string("path"),
        frontend = request?.string("frontend"),
        target = args?.string("target"),
        buildArgs = buildArgs(args),
        materials = dependencies,
        startedOn = metadata?.string("startedOn"),
        finishedOn = metadata?.string("finishedOn"),
        reproducible = metadata?.boolean("buildkit_reproducible") ?: metadata?.boolean("reproducible"),
        invocationId = metadata?.string("invocationID") ?: metadata?.string("invocationId"),
    )
}

/** The BuildKit metadata key of a provenance's metadata. */
private const val BUILDKIT_METADATA = "https://mobyproject.org/buildkit@v1#metadata"

private const val BUILD_ARG_PREFIX = "build-arg:"

/** The `build-arg:` entries of BuildKit's frontend [args], without the prefix. */
private fun buildArgs(args: JsonObject?): Map<String, String> = args.orEmpty().entries
    .filter { it.key.startsWith(BUILD_ARG_PREFIX) }
    .associate { (key, value) -> key.removePrefix(BUILD_ARG_PREFIX) to ((value as? JsonPrimitive)?.content ?: value.toString()) }
    .toSortedMap()

/** A git commit from a digest set: `sha1`, `gitCommit` or `sha256`. */
private fun commitOf(digest: JsonObject): String? = digest.string("sha1") ?: digest.string("gitCommit") ?: digest.string("sha256")

/** A git URI split into repository and ref: `https://github.com/o/r.git#main` or `git+https://...@refs/heads/main`. */
private fun splitGitUri(uri: String?): Pair<String?, String?> {
    if (uri == null) return null to null
    val fragment = uri.substringAfter('#', "").takeIf { it.isNotEmpty() }
    val withoutFragment = uri.substringBefore('#')
    if (withoutFragment.startsWith("git+")) {
        val bare = withoutFragment.removePrefix("git+")
        val at = bare.lastIndexOf('@')
        if (at > bare.indexOf("://") + 3) return bare.substring(0, at) to (fragment ?: bare.substring(at + 1))
        return bare to fragment
    }
    return withoutFragment to fragment
}

private fun material(obj: JsonObject): ProvenanceMaterial? {
    val uri = obj.string("uri") ?: return null
    val digests = obj.obj("digest")
    val digest = digests?.let { set ->
        val algorithm = if (set.containsKey("sha256")) "sha256" else set.keys.firstOrNull()
        algorithm?.let { a -> set.string(a)?.let { "$a:$it" } }
    }
    return ProvenanceMaterial(uri, digest, dockerImage(uri))
}

/**
 * The image reference of a `pkg:docker` purl: `pkg:docker/alpine@3.20?platform=...` is `alpine:3.20`,
 * `pkg:docker/ghcr.io/org/app@sha256:...` is `ghcr.io/org/app@sha256:...`; a `repository_url` qualifier names the
 * registry.
 */
internal fun dockerImage(uri: String): String? {
    val purl = Purl.parse(uri)?.takeIf { it.type == "docker" } ?: return null
    val repository = purl.qualifiers["repository_url"]?.trimEnd('/')
    val path = listOfNotNull(purl.namespace, purl.name).joinToString("/")
    val name = if (repository != null && !path.startsWith(repository)) "$repository/${purl.name}" else path
    val version = purl.version ?: return name
    return if (version.contains(':')) "$name@$version" else "$name:$version"
}

private fun checkBaseImage(client: RegistryClient, material: ProvenanceMaterial): ProvenanceMaterial {
    val reference = material.image?.let(ImageReference::parseOrNull) ?: return material
    val built = material.digest?.let { runCatching { Digest.parse(it) }.getOrNull() }
    val check = when {
        reference.digest != null -> BaseImageCheck("pinned", message = "referenced by digest")
        built == null -> BaseImageCheck("unknown", message = "the provenance records no digest")
        else -> lookUpBase(client, reference, built)
    }
    return material.copy(baseImage = check)
}

private fun lookUpBase(client: RegistryClient, reference: ImageReference, built: Digest): BaseImageCheck = try {
    val head = client.headManifest(reference)
    when {
        head == null -> BaseImageCheck("missing", message = "the tag no longer exists")

        head.digest == built -> BaseImageCheck("current")

        // the provenance may name the platform manifest of the index the tag points to
        (client.manifest(reference).parsed as? ImageIndex)?.manifests?.any { it.digest == built } == true -> BaseImageCheck("current")

        else -> BaseImageCheck("updated", head.digest.toString(), "the tag now points to another image; rebuild to pick it up")
    }
} catch (e: KircException) {
    BaseImageCheck("unknown", message = e.message)
} catch (e: IOException) {
    BaseImageCheck("unknown", message = e.message)
}

private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())

private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
