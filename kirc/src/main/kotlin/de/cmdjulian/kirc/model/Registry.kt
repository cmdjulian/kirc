package de.cmdjulian.kirc.model

/**
 * The registry part of an image reference: a host name or IP address with an optional port, e.g. `docker.io`,
 * `localhost:5000`, `[::1]:5000`.
 *
 * The legacy Docker Hub name `index.docker.io` is normalized to [DOCKER_HUB] like the Docker CLI does. Case is kept
 * as given.
 *
 * @property value the registry as it appears in references, including the port
 */
public class Registry(value: String) {
    public val value: String = if (value == LEGACY_DOCKER_HUB) DOCKER_HUB_NAME else value

    init {
        require(value.length <= ReferenceGrammar.REFERENCE_TOTAL_LENGTH_MAX && ReferenceGrammar.anchoredDomain.matches(value)) {
            "invalid registry: \"${value.take(ReferenceGrammar.REFERENCE_TOTAL_LENGTH_MAX)}\""
        }
    }

    // The ':' before the port; a ':' inside the brackets of an IPv6 address is not one.
    private val portSeparator: Int
        get() = value.lastIndexOf(':').takeIf { it > value.lastIndexOf(']') } ?: -1

    /** The host without the port. IPv6 addresses keep their brackets, e.g. `[::1]`. */
    public val host: String get() = if (portSeparator < 0) value else value.substring(0, portSeparator)

    /** The port, or `null` if none is given or it does not fit in an `Int` (the grammar allows any digits). */
    public val port: Int?
        get() = if (portSeparator < 0) null else value.substring(portSeparator + 1).toIntOrNull()

    /** Whether this is Docker Hub. */
    public val isDockerHub: Boolean get() = value == DOCKER_HUB_NAME

    /**
     * The host (and port) the registry API is served from: `registry-1.docker.io` for Docker Hub, [value] otherwise.
     */
    public val apiHost: String get() = if (isDockerHub) DOCKER_HUB_API_HOST else value

    override fun equals(other: Any?): Boolean = other is Registry && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        internal const val DOCKER_HUB_NAME: String = "docker.io"
        internal const val LEGACY_DOCKER_HUB: String = "index.docker.io"

        /** The host serving the Docker Hub registry API. */
        public const val DOCKER_HUB_API_HOST: String = "registry-1.docker.io"

        /** Docker Hub (`docker.io`), the default registry of references without a registry. */
        @JvmField
        public val DOCKER_HUB: Registry = Registry(DOCKER_HUB_NAME)
    }
}
