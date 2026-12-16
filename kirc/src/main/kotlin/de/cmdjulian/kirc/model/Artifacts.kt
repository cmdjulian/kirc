package de.cmdjulian.kirc.model

/**
 * Whether an index entry or manifest of [artifactType] is an artifact (a signature, an SBOM, an attestation), not a
 * container image. An image may name its config media type as its artifact type (the OCI image spec allows it, and
 * Chainguard's indexes do), so an image config type is no artifact.
 */
internal fun isArtifactType(artifactType: String?): Boolean =
    artifactType != null && artifactType != MediaTypes.OCI_CONFIG && artifactType != MediaTypes.DOCKER_CONFIG
