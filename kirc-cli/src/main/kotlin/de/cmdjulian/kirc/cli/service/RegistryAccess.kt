package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.coroutines.suspending
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.JdkHttpTransport
import java.nio.file.Path

/**
 * How an operation authenticates against a registry: the CLI's `--creds`, `--username`, `--password`, `--no-creds`
 * and `--authfile`. Without any of them the Docker config and its credential helpers are used, as by `docker`.
 */
internal data class AuthSettings(
    val creds: String? = null,
    val username: String? = null,
    val password: String? = null,
    val noCreds: Boolean = false,
    val authfile: Path? = null,
) {
    /** Whether explicit credentials (`creds`, `username`, `password`) or `noCreds` were given. */
    val isExplicit: Boolean get() = noCreds || creds != null || username != null || password != null

    /**
     * The credentials of these settings. Explicit credentials are bound to [registry]: every other registry gets the
     * auth file chain, so a password meant for one registry is never sent to another one the client talks to (e.g. the
     * source of a cross-registry copy or its token realm). Without [registry] they apply to every registry.
     */
    fun resolveProvider(fallbackAuthfile: Path? = null, registry: Registry? = null): CredentialProvider =
        providerWithAuthfile(authfile ?: fallbackAuthfile, registry)

    /** Like [resolveProvider], with the auth file chain read from [file] (the Docker config if `null`), not from [authfile]. */
    fun providerWithAuthfile(file: Path?, registry: Registry? = null): CredentialProvider {
        if (noCreds) return CredentialProvider.anonymous()
        val chain = if (file != null) CredentialProvider.fromDockerConfig(file) else CredentialProvider.dockerConfig()
        val explicit = parseExplicitCredentials() ?: return chain
        if (registry == null) return CredentialProvider.of(explicit)
        return CredentialProvider { if (it == registry) explicit else chain.credentials(it) }
    }

    private fun parseExplicitCredentials(): Credentials? {
        creds?.let { raw ->
            val colon = raw.indexOf(':')
            return if (colon == -1) Credentials.basic(raw, "") else Credentials.basic(raw.substring(0, colon), raw.substring(colon + 1))
        }
        if (username != null || password != null) return Credentials.basic(username.orEmpty(), password.orEmpty())
        return null
    }

    // never print a password, e.g. in a failed test's data class diff
    override fun toString(): String =
        "AuthSettings(creds=${creds?.let { "***" }}, username=$username, password=${password?.let { "***" }}, " +
            "noCreds=$noCreds, authfile=$authfile)"
}

/**
 * How an operation reaches one side (source or destination) of a registry: its credentials, `--insecure` and the
 * [cache] its client reads the blobs of registry images through (`null`: none, as with `--no-cache`).
 */
internal data class RegistryAccess(
    val auth: AuthSettings = AuthSettings(),
    val insecure: Boolean = false,
    val cache: BlobCache? = null,
    val insecureRegistries: Set<String> = emptySet(),
)

/**
 * Creates the client for [registries]; with [access] insecure they may be reached over plain HTTP, see [registryClient].
 * [maxParallel] is the operation's parallelism, see [registryClient]. The client reads blobs through the cache of
 * [access].
 */
internal fun createClient(
    access: RegistryAccess,
    registries: Collection<Registry>,
    fallbackAuthfile: Path? = null,
    maxParallel: Int? = null,
): SuspendingRegistryClient {
    val insecureHosts = if (access.insecure) {
        registries
    } else {
        registries.filter { it.toString() in access.insecureRegistries || it.host in access.insecureRegistries }
    }
    return buildRegistryClient(access.auth.resolveProvider(fallbackAuthfile), insecureHosts, maxParallel, access.cache)
}

/**
 * Creates a client using [credentials]. With [insecure] every one of [registries] is marked insecure, so plain `http`
 * is tried after `https` failed, and TLS certificates are not verified. [maxParallel] is the operation's parallelism:
 * the library clamps the parallelism of each transfer to the client's `maxParallelTransfers` (5 by default), so the
 * client gets the operation's value. Every blob the client reads goes through [cache] (`null`: none).
 */
internal fun registryClient(
    credentials: CredentialProvider,
    insecure: Boolean,
    registries: Collection<Registry>,
    maxParallel: Int? = null,
    cache: BlobCache? = null,
): SuspendingRegistryClient = buildRegistryClient(
    credentials = credentials,
    insecureHosts = if (insecure) registries else emptyList(),
    maxParallel = maxParallel,
    cache = cache,
)

private fun buildRegistryClient(
    credentials: CredentialProvider,
    insecureHosts: Collection<Registry>,
    maxParallel: Int?,
    cache: BlobCache?,
): SuspendingRegistryClient {
    if (maxParallel != null && maxParallel < 1) throw InvalidRequestException("--parallelism must be at least 1")
    return RegistryClient {
        credentials {
            provider(credentials)
        }
        if (maxParallel != null) {
            transfers { this.maxParallel = maxParallel }
        }
        blobCache = cache
        if (insecureHosts.isNotEmpty()) {
            hosts {
                insecureHosts.forEach(::insecure)
            }
            transport(JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
        }
    }.suspending()
}

/**
 * The credentials of an operation that reads source images and writes the result to one destination registry
 * (`index create`, `mutate`). [auth] (the unprefixed options) applies to the destination only; [destAuth] wins over it.
 * [srcAuth] applies to the source registry. Explicit credentials are bound to their registry, so a password is never
 * sent to another registry the operation talks to: without [srcAuth] (its auth file included), a source on the
 * destination registry gets the destination credentials and any other registry the auth file chain ([auth]'s auth
 * file or the Docker config).
 */
internal class SourceDestinationAuth(
    private val auth: AuthSettings,
    private val srcAuth: AuthSettings,
    private val destAuth: AuthSettings,
) {
    /** `destAuth`'s auth file wins over `auth`'s, whichever settings give explicit credentials. */
    private val destinationAuthfile: Path? get() = destAuth.authfile ?: auth.authfile

    /** Whether any source setting, the source auth file included, was given. */
    private val hasSourceOptions: Boolean get() = srcAuth.isExplicit || srcAuth.authfile != null

    /** The credentials for the [destination] registry, the auth file chain for other registries. */
    fun destination(destination: Registry): CredentialProvider =
        (if (destAuth.isExplicit) destAuth else auth).providerWithAuthfile(destinationAuthfile, destination)

    /** The credentials for the [sources] read for a result pushed to [destination]. */
    fun source(sources: Collection<Registry>, destination: Registry): CredentialProvider {
        val registries = sources.distinct()
        if (hasSourceOptions) {
            if (srcAuth.isExplicit && !srcAuth.noCreds && registries.size > 1) {
                throw InvalidRequestException(
                    "--src-creds, --src-username and --src-password need all sources on one registry, got ${registries.joinToString()}",
                )
            }
            return srcAuth.resolveProvider(auth.authfile, registries.singleOrNull())
        }
        val destinationProvider = destination(destination)
        val chain = srcAuth.resolveProvider(auth.authfile)
        return CredentialProvider { if (it == destination) destinationProvider.credentials(it) else chain.credentials(it) }
    }
}
