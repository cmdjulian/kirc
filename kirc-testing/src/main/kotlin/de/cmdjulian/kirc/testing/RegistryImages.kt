package de.cmdjulian.kirc.testing

import org.testcontainers.utility.DockerImageName

/** The images [RegistryContainer] runs by default, the versions kirc's own integration tests use. */
public object RegistryImages {
    /** The CNCF distribution registry, version 3 (`registry:3.1.2`), the default of [RegistryContainer]. */
    @JvmField
    public val DISTRIBUTION: DockerImageName = DockerImageName.parse("registry:3.1.2")

    /** The CNCF distribution registry, version 2 (`registry:2.8.3`). */
    @JvmField
    public val DISTRIBUTION_2: DockerImageName = DockerImageName.parse("registry:2.8.3")

    /** The token service for [RegistryContainer.Auth.TOKEN] (`cesanta/docker_auth:1.14.0`, 1.14 or newer is required). */
    @JvmField
    public val DOCKER_AUTH: DockerImageName = DockerImageName.parse("cesanta/docker_auth:1.14.0")
}
