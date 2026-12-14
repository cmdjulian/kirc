package de.cmdjulian.kirc.image

/**
 * The layout of an image archive (a tar file). As an option it chooses the layout an export writes
 * (`export(ref, path, ArchiveFormat.OCI)`); the default is [DOCKER_25].
 */
public enum class ArchiveFormat : ExportOption {
    /**
     * What `docker save` writes since Docker 25: an OCI image layout (`oci-layout`, `index.json`, `blobs/`) plus the
     * `manifest.json` and `repositories` of the older format, so every Docker version and containerd load it.
     */
    DOCKER_25,

    /** A plain OCI image layout (`oci-layout`, `index.json`, `blobs/`), as `skopeo copy … oci-archive:` writes it. */
    OCI,

    /**
     * What `docker save` wrote before Docker 25: `manifest.json` naming a config file and one `layer.tar` per layer,
     * plus `repositories`; no manifests. It can only hold container images (image manifests with a Docker or OCI image
     * config): exporting an image without one, such as an OCI artifact or Helm chart, fails with an
     * [IllegalArgumentException].
     */
    LEGACY,
}
