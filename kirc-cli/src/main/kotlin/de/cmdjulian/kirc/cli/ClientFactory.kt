package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.coroutines.suspending
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.JdkHttpTransport
import java.nio.file.Path

internal class AuthOptions(prefix: String = "") :
    OptionGroup(
        name = if (prefix.isEmpty()) "Authentication" else "${prefix.removeSuffix("-").replaceFirstChar(Char::uppercase)} authentication",
    ) {
    val creds: String? by option("--${prefix}creds", help = "Credentials (USERNAME[:PASSWORD])")
    val username: String? by option("--${prefix}username", help = "Username for registry authentication")
    val password: String? by option("--${prefix}password", help = "Password for registry authentication")
    val noCreds: Boolean by option("--${prefix}no-creds", help = "Do not use credentials").flag()
    val authfile: Path? by option("--${prefix}authfile", help = "Path to Docker/containers auth file").path()

    /** Whether any explicit credential option (`--creds`, `--username`, `--password`) or `--no-creds` was given. */
    val isExplicit: Boolean get() = noCreds || creds != null || username != null || password != null

    /**
     * The credentials of these options. Explicit credentials (`--creds`, `--username`, `--password`) are bound to
     * [registry]: every other registry gets the auth file chain, so a password meant for one registry is never sent
     * to another one the client talks to (e.g. the source of a cross-registry copy or its token realm). Without
     * [registry] they apply to every registry.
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
            return if (colon == -1) {
                Credentials.basic(raw, "")
            } else {
                Credentials.basic(raw.substring(0, colon), raw.substring(colon + 1))
            }
        }
        if (username != null || password != null) {
            return Credentials.basic(username.orEmpty(), password.orEmpty())
        }
        return null
    }
}

internal class TlsOptions(prefix: String = "") :
    OptionGroup(
        name = if (prefix.isEmpty()) "TLS" else "${prefix.removeSuffix("-").replaceFirstChar(Char::uppercase)} TLS",
    ) {
    val insecure: Boolean by option(
        "--${prefix}insecure",
        help = "Allow HTTP or skip TLS certificate verification",
    ).flag()
}

/**
 * The `--platform` option. A [singleFor] command (its name) takes at most one platform, see [selectedPlatform]; the
 * others select several. [default] is what the help names as the selection without `--platform`.
 */
internal class PlatformOptions(private val singleFor: String? = null, default: String = "current platform") :
    OptionGroup(name = "Platform") {
    private val rawPlatforms: List<String> by option(
        "--platform",
        help = if (singleFor != null) {
            "Target platform (os/arch[/variant]) (default: $default)"
        } else {
            "Target platform (os/arch[/variant]); repeat or separate with commas to select multiple (default: $default)"
        },
    ).multiple()

    /** The `--platform` values, comma separated values split into one entry each. */
    val platforms: List<String> get() = rawPlatforms.flatMap { it.split(',') }.map(String::trim).filter(String::isNotEmpty)

    fun toFilter(all: Boolean = false): PlatformFilter {
        if (all) {
            if (platforms.isNotEmpty()) throw UsageError("--all and --platform exclude each other")
            return PlatformFilter.all()
        }
        val parsed = platforms.map(::parsePlatform)
        return when (parsed.size) {
            0 -> PlatformFilter.current()
            1 -> PlatformFilter.single(parsed.single())
            else -> PlatformFilter.matching(parsed)
        }
    }

    fun selectedPlatform(): Platform? {
        if (platforms.size > 1) throw UsageError("${singleFor ?: "this command"} accepts at most one --platform")
        return platforms.singleOrNull()?.let(::parsePlatform)
    }

    private fun parsePlatform(value: String): Platform = Platform.parseOrNull(value) ?: throw UsageError("invalid platform: $value")
}

/**
 * Creates the client for [registries]; with [tls] insecure they may be reached over plain HTTP, see [registryClient].
 * [maxParallel] is the command's `-j/--parallelism`, see [registryClient].
 */
internal fun createClient(
    auth: AuthOptions,
    tls: TlsOptions,
    registries: Collection<Registry>,
    fallbackAuthfile: Path? = null,
    maxParallel: Int? = null,
): SuspendingRegistryClient = registryClient(auth.resolveProvider(fallbackAuthfile), tls.insecure, registries, maxParallel)

/**
 * Creates a client using [credentials]. With [insecure] (`--insecure`) every one of [registries] is marked insecure,
 * so plain `http` is tried after `https` failed, and TLS certificates are not verified. [maxParallel] is the command's
 * `-j/--parallelism`: the library clamps the parallelism of each transfer to the client's `maxParallelTransfers`
 * (5 by default), so the client gets the command's value.
 */
internal fun registryClient(
    credentials: CredentialProvider,
    insecure: Boolean,
    registries: Collection<Registry>,
    maxParallel: Int? = null,
): SuspendingRegistryClient = RegistryClient {
    credentials {
        provider(credentials)
    }
    if (maxParallel != null) {
        if (maxParallel < 1) throw UsageError("--parallelism must be at least 1")
        transfers { this.maxParallel = maxParallel }
    }
    if (insecure) {
        hosts {
            registries.forEach(::insecure)
        }
        transport(JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
    }
}.suspending()

/**
 * The credentials of a command that reads source images and writes the result to one destination registry
 * (`index create`, `mutate`). The unprefixed [auth] options apply to the destination only; `--dest-*` win over them.
 * `--src-*` apply to the source registry. Explicit credentials are bound to their registry, so a password is never
 * sent to another registry the command talks to: without `--src-*` (`--src-authfile` included), a source on the
 * destination registry gets the destination credentials and any other registry the auth file chain (`--authfile` or
 * the Docker config).
 */
internal class SourceDestinationAuth(private val auth: AuthOptions, private val srcAuth: AuthOptions, private val destAuth: AuthOptions) {
    /** `--dest-authfile` wins over `--authfile`, whichever option group gives explicit credentials. */
    private val destinationAuthfile: Path? get() = destAuth.authfile ?: auth.authfile

    /** Whether any `--src-*` option, `--src-authfile` included, was given. */
    private val hasSourceOptions: Boolean get() = srcAuth.isExplicit || srcAuth.authfile != null

    /** The credentials for the [destination] registry, the auth file chain for other registries. */
    fun destination(destination: Registry): CredentialProvider =
        (if (destAuth.isExplicit) destAuth else auth).providerWithAuthfile(destinationAuthfile, destination)

    /** The credentials for the [sources] read for a result pushed to [destination]. */
    fun source(sources: Collection<Registry>, destination: Registry): CredentialProvider {
        val registries = sources.distinct()
        if (hasSourceOptions) {
            if (srcAuth.isExplicit && !srcAuth.noCreds && registries.size > 1) {
                throw UsageError(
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
