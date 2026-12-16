package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.classifyAttestation
import de.cmdjulian.kirc.cli.supplychain.sigstore.COSIGN_SIGN_PREDICATE
import de.cmdjulian.kirc.model.ImageManifest

/** The OCI annotation naming the file a layer holds (ORAS, Helm and Docker artifacts set it). */
internal const val TITLE_ANNOTATION = "org.opencontainers.image.title"

/** The BuildKit cache config media type of a registry cache manifest (`--cache-to type=registry`). */
internal const val BUILDKIT_CACHE_CONFIG = "application/vnd.buildkit.cacheconfig.v0"

/** The config media type of a Helm chart pushed to an OCI registry (`helm push`). */
internal const val HELM_CONFIG_MEDIA_TYPE = "application/vnd.cncf.helm.config.v1+json"

/** The layer media type of a Helm chart's packaged `.tgz`. */
internal const val HELM_CHART_MEDIA_TYPE = "application/vnd.cncf.helm.chart.content.v1.tar+gzip"

/** The layer media type of a Helm chart's provenance file (`helm package --sign`). */
internal const val HELM_PROVENANCE_MEDIA_TYPE = "application/vnd.cncf.helm.chart.provenance.v1.prov"

/** The config key BuildKit's inline cache (`--cache-to type=inline`) is stored under. */
internal const val INLINE_CACHE_KEY = "moby.buildkit.cache.v0"

/** What a non-image manifest is, by its artifact type, config media type and layers. */
internal enum class ArtifactKind(val id: String, val label: String) {
    SBOM("sbom", "SBOM"),
    PROVENANCE("provenance", "SLSA provenance"),
    ATTESTATION("attestation", "in-toto attestation"),
    SIGNATURE("signature", "signature"),
    CACHE("cache", "BuildKit cache"),
    HELM("helm", "Helm chart"),
    COMPOSE("compose", "Docker Compose project"),
    MODEL("model", "Docker model"),
    WASM("wasm", "WebAssembly module"),
    ARTIFACT("artifact", "OCI artifact"),
    ;

    companion object {
        /** The kind [id] names (an attestation classification such as `sbom`), [ATTESTATION] for unknown ones. */
        fun ofAttestation(id: String): ArtifactKind = entries.firstOrNull { it.id == id } ?: ATTESTATION
    }
}

/** The kind of the artifact [manifest]; a container image is no artifact, check [nonImageError] first. */
internal fun artifactKind(manifest: ImageManifest): ArtifactKind {
    val types = (listOfNotNull(manifest.artifactType, manifest.config.mediaType) + manifest.layers.map { it.mediaType })
        .joinToString(" ")
        .lowercase()
    val predicateTypes = manifest.layers.mapNotNull { it.annotations[PREDICATE_TYPE_ANNOTATION] }
    return when {
        manifest.config.mediaType == BUILDKIT_CACHE_CONFIG -> ArtifactKind.CACHE

        "helm" in types -> ArtifactKind.HELM

        "vnd.docker.ai." in types -> ArtifactKind.MODEL

        "compose" in types -> ArtifactKind.COMPOSE

        "wasm" in types -> ArtifactKind.WASM

        predicateTypes.isNotEmpty() || "in-toto" in types -> ArtifactKind.ofAttestation(
            classifyAttestation(predicateTypes.firstOrNull(), manifest.layers.firstOrNull()?.mediaType, manifest.artifactType),
        )

        "cosign" in types || "sigstore" in types -> {
            val predicate = manifest.annotations[BUNDLE_PREDICATE_TYPE_ANNOTATION]
            if (predicate == null || predicate == COSIGN_SIGN_PREDICATE) {
                ArtifactKind.SIGNATURE
            } else {
                ArtifactKind.ofAttestation(classifyAttestation(predicate, null, null))
            }
        }

        "spdx" in types || "cyclonedx" in types -> ArtifactKind.SBOM

        else -> ArtifactKind.ARTIFACT
    }
}
