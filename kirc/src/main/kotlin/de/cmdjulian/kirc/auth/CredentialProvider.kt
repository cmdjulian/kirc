package de.cmdjulian.kirc.auth

import de.cmdjulian.kirc.docker.DockerConfigCredentialProvider
import de.cmdjulian.kirc.model.Registry
import java.nio.file.Path

/**
 * Looks up the [Credentials] for a registry. Called when kirc first needs credentials for a registry and again after
 * the registry rejected them, so implementations may be slow (e.g. run a credential helper) but should not cache
 * forever. Must be thread-safe.
 */
public fun interface CredentialProvider {
    /**
     * The credentials for [registry], [Credentials.Anonymous] if there are none.
     *
     * @throws InterruptedException if the calling thread is interrupted while waiting, e.g. for a credential helper
     */
    @Throws(InterruptedException::class)
    public fun credentials(registry: Registry): Credentials

    public companion object {
        /** Anonymous access to every registry. */
        @JvmStatic
        public fun anonymous(): CredentialProvider = CredentialProvider { Credentials.Anonymous }

        /** The same [credentials] for every registry. */
        @JvmStatic
        public fun of(credentials: Credentials): CredentialProvider = CredentialProvider { credentials }

        /** [credentials] for [registry] (e.g. `ghcr.io`, `localhost:5000`), anonymous for all others. */
        @JvmStatic
        public fun of(registry: String, credentials: Credentials): CredentialProvider = of(mapOf(Registry(registry) to credentials))

        /** The credentials of [credentials] per registry, anonymous for registries not in the map. */
        @JvmStatic
        public fun of(credentials: Map<Registry, Credentials>): CredentialProvider {
            val copy = credentials.toMap()
            return CredentialProvider { copy[it] ?: Credentials.Anonymous }
        }

        /** Asks [providers] in order and returns the first credentials that are not anonymous. */
        @JvmStatic
        public fun chain(vararg providers: CredentialProvider): CredentialProvider = chain(providers.toList())

        /**
         * The credentials Docker would use: `DOCKER_AUTH_CONFIG`, then `$DOCKER_CONFIG/config.json` or
         * `~/.docker/config.json`, with credential helpers. See [DockerConfigCredentialProvider].
         */
        @JvmStatic
        public fun dockerConfig(): CredentialProvider = DockerConfigCredentialProvider.create()

        /** The credentials of the Docker `config.json` at [path], with credential helpers. See [DockerConfigCredentialProvider]. */
        @JvmStatic
        public fun fromDockerConfig(path: Path): CredentialProvider = DockerConfigCredentialProvider.builder().configFile(path).build()

        /** Asks [providers] in order and returns the first credentials that are not anonymous. */
        @JvmStatic
        public fun chain(providers: List<CredentialProvider>): CredentialProvider {
            val copy = providers.toList()
            return CredentialProvider { registry ->
                copy.asSequence().map { it.credentials(registry) }.firstOrNull { it != Credentials.Anonymous }
                    ?: Credentials.Anonymous
            }
        }
    }
}
