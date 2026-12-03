package de.cmdjulian.kirc.testing

import org.testcontainers.utility.DockerImageName

/** Registry images used by the Testcontainers fixtures (implemented in a later phase). */
public object RegistryImages {
    public val DISTRIBUTION: DockerImageName = DockerImageName.parse("registry:3")
}
