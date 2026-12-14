package de.cmdjulian.kirc.auth

/**
 * Credentials for a registry, as found in Docker's `config.json`. [toString] never shows secrets.
 */
@Suppress("AbstractClassCanBeInterface") // public API: a sealed interface would change the ABI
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
        override fun equals(other: Any?): Boolean = other is Basic && other.username == username && other.password == password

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

        override fun hashCode(): Int = 31 * token.hashCode() + username.hashCode()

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
