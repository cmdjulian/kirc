package de.cmdjulian.kirc.auth

import de.cmdjulian.kirc.docker.DockerConfigCredentialProvider
import de.cmdjulian.kirc.model.Registry
import java.nio.file.Path

/**
 * Credentials for a registry, as found in Docker's `config.json`. [toString] never shows secrets.
 */
public sealed class Credentials {
    /** No credentials: anonymous access, anonymous tokens are still requested where the registry wants them. */
    public data object Anonymous : Credentials() {
        override fun toString(): String = "Anonymous"
    }

    /**
     * User name and password (or personal access token). Sent as Basic authentication to the registry or, for
     * registries using token authentication, to the token service.
     */
    public class Basic(public val username: String, public val password: String) : Credentials() {
        override fun equals(other: Any?): Boolean =
            other is Basic && other.username == username && other.password == password

        override fun hashCode(): Int = 31 * username.hashCode() + password.hashCode()

        override fun toString(): String = "Basic(username=$username, password=****)"
    }

    /**
     * An OAuth2 refresh token (`identitytoken` in `config.json`), exchanged at the token service for access tokens.
     *
     * @property username the user name stored next to the token (Docker keeps it in `auth`), informational only: the
     *   token alone identifies the account, `null` if unknown
     */
    public class IdentityToken(public val username: String?, public val token: String) : Credentials() {
        /** An identity token without user name. */
        public constructor(token: String) : this(null, token)

        override fun equals(other: Any?): Boolean = other is IdentityToken && other.token == token && other.username == username

        override fun hashCode(): Int = 31 * token.hashCode() + (username?.hashCode() ?: 0)

        override fun toString(): String = if (username == null) "IdentityToken(****)" else "IdentityToken(username=$username, token=****)"
    }

    /** A bearer token sent to the registry as is (`registrytoken` in `config.json`). */
    public class RegistryToken(public val token: String) : Credentials() {
        override fun equals(other: Any?): Boolean = other is RegistryToken && other.token == token

        override fun hashCode(): Int = token.hashCode()

        override fun toString(): String = "RegistryToken(****)"
    }

    public companion object {
        /** [Anonymous]. */
        @JvmStatic
        public fun anonymous(): Credentials = Anonymous

        /** [Basic] credentials. */
        @JvmStatic
        public fun basic(username: String, password: String): Credentials = Basic(username, password)

        /** An [IdentityToken] (OAuth2 refresh token). */
        @JvmStatic
        public fun identityToken(token: String): Credentials = IdentityToken(token)

        /** An [IdentityToken] (OAuth2 refresh token) with the user name it belongs to. */
        @JvmStatic
        public fun identityToken(username: String?, token: String): Credentials = IdentityToken(username, token)

        /** A [RegistryToken] (bearer token sent as is). */
        @JvmStatic
        public fun registryToken(token: String): Credentials = RegistryToken(token)
    }
}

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
        public fun of(registry: String, credentials: Credentials): CredentialProvider =
            of(mapOf(Registry(registry) to credentials))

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
