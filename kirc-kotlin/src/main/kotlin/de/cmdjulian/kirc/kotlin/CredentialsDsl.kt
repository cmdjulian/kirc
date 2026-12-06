package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Registry
import java.nio.file.Path

/**
 * Where the credentials of a [RegistryClient] come from. Per-registry credentials ([registry]) are asked first, then
 * the sources ([dockerConfig], [provider], [anyRegistry]) in the order they were added; the first credentials that
 * are not anonymous win. Nothing configured means anonymous access.
 *
 * ```kotlin
 * credentials {
 *     registry("ghcr.io") { basic("bot", token) }
 *     dockerConfig()
 * }
 * ```
 */
@KircDsl
public class CredentialsDsl internal constructor() {
    private val registries = LinkedHashMap<Registry, Credentials>()
    private val sources = ArrayList<Source>()

    /** [credentials] for [registry] (e.g. `ghcr.io`, `localhost:5000`), see [RegistryClient.Builder.credentials]. */
    public fun registry(registry: String, credentials: Credentials) {
        registry(Registry(registry), credentials)
    }

    /** See [registry]. */
    public fun registry(registry: Registry, credentials: Credentials) {
        require(registries.putIfAbsent(registry, credentials) == null) { "credentials for ${registry.value} given twice" }
    }

    /** The credentials [block] creates for [registry], e.g. `registry("ghcr.io") { basic("bot", token) }`. */
    public fun registry(registry: String, block: CredentialsFactory.() -> Credentials) {
        registry(registry, CredentialsFactory.block())
    }

    /** See [registry]. */
    public fun registry(registry: Registry, block: CredentialsFactory.() -> Credentials) {
        registry(registry, CredentialsFactory.block())
    }

    /**
     * The credentials Docker would use: `DOCKER_AUTH_CONFIG`, `config.json` and credential helpers, see
     * [RegistryClient.Builder.dockerCredentials].
     */
    public fun dockerConfig() {
        sources += Source.DockerConfig
    }

    /** The credentials of the Docker `config.json` at [path], with credential helpers, see [CredentialProvider.fromDockerConfig]. */
    public fun dockerConfig(path: Path) {
        sources += Source.Provider(CredentialProvider.fromDockerConfig(path))
    }

    /** Credentials from [provider], see [RegistryClient.Builder.credentials]. */
    public fun provider(provider: CredentialProvider) {
        sources += Source.Provider(provider)
    }

    /** The same [credentials] for every registry, see [RegistryClient.Builder.credentials]. */
    public fun anyRegistry(credentials: Credentials) {
        sources += Source.Fixed(credentials)
    }

    /** The credentials [block] creates for every registry, e.g. `anyRegistry { basic("user", password) }`. */
    public fun anyRegistry(block: CredentialsFactory.() -> Credentials) {
        anyRegistry(CredentialsFactory.block())
    }

    internal fun applyTo(builder: RegistryClient.Builder) {
        val single = sources.singleOrNull()
        when {
            registries.isEmpty() && sources.isEmpty() -> Unit

            registries.isEmpty() && single is Source.DockerConfig -> builder.dockerCredentials()

            registries.isEmpty() && single is Source.Fixed -> builder.credentials(single.credentials)

            registries.isEmpty() && single is Source.Provider -> builder.credentials(single.provider)

            sources.isEmpty() && registries.size == 1 -> registries.entries.single().let { (registry, credentials) ->
                builder.credentials(registry.value, credentials)
            }

            else -> {
                val perRegistry = registries.takeIf { it.isNotEmpty() }?.let(CredentialProvider::of)
                builder.credentials(CredentialProvider.chain(listOfNotNull(perRegistry) + sources.map { it.provider() }))
            }
        }
    }

    private sealed interface Source {
        fun provider(): CredentialProvider

        data object DockerConfig : Source {
            override fun provider(): CredentialProvider = CredentialProvider.dockerConfig()
        }

        class Fixed(val credentials: Credentials) : Source {
            override fun provider(): CredentialProvider = CredentialProvider.of(credentials)
        }

        class Provider(val provider: CredentialProvider) : Source {
            override fun provider(): CredentialProvider = provider
        }
    }
}

/** Creates [Credentials] in the blocks of [CredentialsDsl]: `registry("ghcr.io") { basic("bot", token) }`. */
@KircDsl
public object CredentialsFactory {
    /** [Credentials.Basic]: user name and password or personal access token. */
    public fun basic(username: String, password: String): Credentials = Credentials.basic(username, password)

    /** [Credentials.IdentityToken]: an OAuth2 refresh token. */
    public fun identityToken(token: String): Credentials = Credentials.identityToken(token)

    /** [Credentials.IdentityToken]: an OAuth2 refresh token with the user name it belongs to. */
    public fun identityToken(username: String?, token: String): Credentials = Credentials.identityToken(username, token)

    /** [Credentials.RegistryToken]: a bearer token sent to the registry as is. */
    public fun registryToken(token: String): Credentials = Credentials.registryToken(token)

    /** [Credentials.Anonymous]: no credentials. */
    public fun anonymous(): Credentials = Credentials.anonymous()
}
