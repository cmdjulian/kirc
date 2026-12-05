package de.cmdjulian.kirc.model

/** Media types of the OCI image spec and Docker image manifest v2 schema 2. */
public object MediaTypes {
    /** OCI image manifest. */
    public const val OCI_MANIFEST: String = "application/vnd.oci.image.manifest.v1+json"

    /** OCI image index. */
    public const val OCI_INDEX: String = "application/vnd.oci.image.index.v1+json"

    /** OCI image config. */
    public const val OCI_CONFIG: String = "application/vnd.oci.image.config.v1+json"

    /** OCI uncompressed layer. */
    public const val OCI_LAYER_TAR: String = "application/vnd.oci.image.layer.v1.tar"

    /** OCI gzip compressed layer. */
    public const val OCI_LAYER_TAR_GZIP: String = "application/vnd.oci.image.layer.v1.tar+gzip"

    /** OCI zstd compressed layer. */
    public const val OCI_LAYER_TAR_ZSTD: String = "application/vnd.oci.image.layer.v1.tar+zstd"

    /** OCI non-distributable uncompressed layer (deprecated by the spec, still found in the wild). */
    public const val OCI_LAYER_NONDISTRIBUTABLE_TAR: String = "application/vnd.oci.image.layer.nondistributable.v1.tar"

    /** OCI non-distributable gzip compressed layer (deprecated by the spec, still found in the wild). */
    public const val OCI_LAYER_NONDISTRIBUTABLE_TAR_GZIP: String =
        "application/vnd.oci.image.layer.nondistributable.v1.tar+gzip"

    /** OCI non-distributable zstd compressed layer (deprecated by the spec, still found in the wild). */
    public const val OCI_LAYER_NONDISTRIBUTABLE_TAR_ZSTD: String =
        "application/vnd.oci.image.layer.nondistributable.v1.tar+zstd"

    /** The OCI empty descriptor `{}`, used as config of artifacts. */
    public const val OCI_EMPTY: String = "application/vnd.oci.empty.v1+json"

    /** Docker image manifest v2 schema 2. */
    public const val DOCKER_MANIFEST: String = "application/vnd.docker.distribution.manifest.v2+json"

    /** Docker manifest list v2 schema 2. */
    public const val DOCKER_MANIFEST_LIST: String = "application/vnd.docker.distribution.manifest.list.v2+json"

    /** Docker image config. */
    public const val DOCKER_CONFIG: String = "application/vnd.docker.container.image.v1+json"

    /** Docker gzip compressed layer. */
    public const val DOCKER_LAYER_GZIP: String = "application/vnd.docker.image.rootfs.diff.tar.gzip"

    /** Docker uncompressed layer. */
    public const val DOCKER_LAYER_TAR: String = "application/vnd.docker.image.rootfs.diff.tar"

    /** Docker foreign layer (Windows base layers that are downloaded from their `urls`). */
    public const val DOCKER_FOREIGN_LAYER_GZIP: String = "application/vnd.docker.image.rootfs.foreign.diff.tar.gzip"

    /** Docker uncompressed foreign layer. */
    public const val DOCKER_FOREIGN_LAYER_TAR: String = "application/vnd.docker.image.rootfs.foreign.diff.tar"

    /** Docker image manifest v2 schema 1 (signed). Not supported, listed to recognize it. */
    public const val DOCKER_MANIFEST_V1_SIGNED: String = "application/vnd.docker.distribution.manifest.v1+prettyjws"

    /** Docker image manifest v2 schema 1. Not supported, listed to recognize it. */
    public const val DOCKER_MANIFEST_V1: String = "application/vnd.docker.distribution.manifest.v1+json"

    /** in-toto attestation layer, used by BuildKit attestation manifests. */
    public const val IN_TOTO: String = "application/vnd.in-toto+json"

    /** The manifest media types kirc can parse, in the order they are sent in `Accept` headers. */
    @JvmField
    public val MANIFEST_TYPES: List<String> = listOf(OCI_INDEX, DOCKER_MANIFEST_LIST, OCI_MANIFEST, DOCKER_MANIFEST)

    /** Returns whether [mediaType] is an image index or manifest list. */
    @JvmStatic
    public fun isIndex(mediaType: String?): Boolean = mediaType == OCI_INDEX || mediaType == DOCKER_MANIFEST_LIST

    /** Returns whether [mediaType] is an OCI or Docker image manifest. */
    @JvmStatic
    public fun isImageManifest(mediaType: String?): Boolean = mediaType == OCI_MANIFEST || mediaType == DOCKER_MANIFEST

    /** Returns whether [mediaType] is a layer that registries do not store (Docker foreign or OCI non-distributable). */
    @JvmStatic
    public fun isNonDistributable(mediaType: String?): Boolean = mediaType == DOCKER_FOREIGN_LAYER_GZIP ||
        mediaType == DOCKER_FOREIGN_LAYER_TAR ||
        mediaType == OCI_LAYER_NONDISTRIBUTABLE_TAR ||
        mediaType == OCI_LAYER_NONDISTRIBUTABLE_TAR_GZIP ||
        mediaType == OCI_LAYER_NONDISTRIBUTABLE_TAR_ZSTD
}

/** Well known annotation keys. */
public object Annotations {
    /** OCI: the reference name of a manifest in an OCI layout `index.json`, e.g. `latest`. */
    public const val REF_NAME: String = "org.opencontainers.image.ref.name"

    /** containerd: the full image name of a manifest in an OCI layout, e.g. `docker.io/library/alpine:3.20`. */
    public const val CONTAINERD_IMAGE_NAME: String = "io.containerd.image.name"

    /** OCI: creation time of the artifact (RFC 3339). */
    public const val CREATED: String = "org.opencontainers.image.created"

    /** BuildKit: the type of an index entry that refers to another one, `attestation-manifest` for attestations. */
    public const val DOCKER_REFERENCE_TYPE: String = "vnd.docker.reference.type"

    /** BuildKit: the digest of the image manifest an attestation manifest belongs to. */
    public const val DOCKER_REFERENCE_DIGEST: String = "vnd.docker.reference.digest"

    /** The value of [DOCKER_REFERENCE_TYPE] for attestation manifests. */
    public const val ATTESTATION_MANIFEST: String = "attestation-manifest"
}
