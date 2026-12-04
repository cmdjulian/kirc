package de.cmdjulian.kirc.testing

import org.testcontainers.utility.DockerImageName

/**
 * The images [RegistryContainer] runs by default, the versions kirc's own integration tests use. Each is pinned by
 * digest (the digest of the tag named in its documentation), so the same image runs on every machine.
 */
public object RegistryImages {
    /** The CNCF distribution registry, version 3 (`registry:3.1.2` by digest), the default of [RegistryContainer]. */
    @JvmField
    public val DISTRIBUTION: DockerImageName =
        DockerImageName.parse("registry@sha256:82f6ff4a7f982960c8aa51617fea3aabc485df6e55cce80d22deb1de36f1bc3c")

    /** The CNCF distribution registry, version 2 (`registry:2.8.3` by digest). */
    @JvmField
    public val DISTRIBUTION_2: DockerImageName =
        DockerImageName.parse("registry@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373")

    /**
     * The token service for [RegistryContainer.Auth.TOKEN] (`cesanta/docker_auth:1.14.0` by digest, 1.14 or newer is
     * required).
     */
    @JvmField
    public val DOCKER_AUTH: DockerImageName =
        DockerImageName.parse("cesanta/docker_auth@sha256:98e0307e0d2dcbafe10098814a97d248143b78ca478693f78c3c0d67fe776ab4")
}
