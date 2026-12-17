package de.cmdjulian.kirc.testing

import org.testcontainers.utility.DockerImageName

/**
 * The images [RegistryContainer] runs by default, the versions kirc's own integration tests use
 * (`integration/compose.yaml`). Each is pinned by digest, so the same image runs on every machine; the tag next to it
 * is for reading (and for Renovate, which updates both).
 */
public object RegistryImages {
    /** The CNCF distribution registry, version 3 (`registry:3.1.4` by digest), the default of [RegistryContainer]. */
    @JvmField
    public val DISTRIBUTION: DockerImageName =
        pinned("registry:3.1.4@sha256:5899cc96578f6bebce9d7cf8a910ced5f15b42ca5914544d2552ba8e89cfb92a")

    /** The CNCF distribution registry, version 2 (`registry:2.8.3` by digest). */
    @JvmField
    public val DISTRIBUTION_2: DockerImageName =
        pinned("registry:2.8.3@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373")

    /**
     * The token service for [RegistryContainer.Auth.TOKEN] (`cesanta/docker_auth:1.14.0` by digest, 1.14 or newer is
     * required).
     */
    @JvmField
    public val DOCKER_AUTH: DockerImageName =
        pinned("cesanta/docker_auth:1.14.0@sha256:98e0307e0d2dcbafe10098814a97d248143b78ca478693f78c3c0d67fe776ab4")

    /** The image `name@digest` of [reference] `name:tag@digest` (Testcontainers does not parse tag and digest). */
    private fun pinned(reference: String): DockerImageName {
        val name = reference.substringBefore('@')
        return DockerImageName.parse("${name.substringBeforeLast(':')}@${reference.substringAfter('@')}")
    }
}
