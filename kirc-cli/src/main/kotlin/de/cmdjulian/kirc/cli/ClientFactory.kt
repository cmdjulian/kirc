package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.cli.service.AuthSettings
import de.cmdjulian.kirc.cli.service.DiskBlobCache
import de.cmdjulian.kirc.cli.service.KircConfig
import de.cmdjulian.kirc.cli.service.RegistryAccess
import de.cmdjulian.kirc.cli.service.platformFilter
import de.cmdjulian.kirc.cli.service.singlePlatform
import de.cmdjulian.kirc.cli.service.splitPlatforms
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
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

    /** These options as the Clikt-free settings the operations take, with [config] defaults applied. */
    fun settings(config: KircConfig = KircConfig()): AuthSettings =
        AuthSettings(creds, username, password, noCreds, authfile ?: config.authfile?.let { Path.of(it) })

    /** Whether any explicit credential option (`--creds`, `--username`, `--password`) or `--no-creds` was given. */
    val isExplicit: Boolean get() = settings().isExplicit

    /** See [AuthSettings.resolveProvider]. */
    fun resolveProvider(fallbackAuthfile: Path? = null, registry: Registry? = null): CredentialProvider =
        settings().resolveProvider(fallbackAuthfile, registry)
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

/** The registry access of [auth] and [tls], with [config] defaults applied. */
internal fun registryAccess(auth: AuthOptions, tls: TlsOptions, config: KircConfig = KircConfig()): RegistryAccess = RegistryAccess(
    auth.settings(config),
    tls.insecure,
    insecureRegistries = config.insecureRegistries.orEmpty().toSet(),
)

/** The registry access of [auth] and [tls], reading and adding blobs through the blob cache of [cache] and [config]. */
internal fun registryAccess(auth: AuthOptions, tls: TlsOptions, cache: CacheOptions, config: KircConfig = KircConfig()): RegistryAccess =
    registryAccess(auth, tls, config).copy(cache = cache.cache(config))

/**
 * `--no-cache` of a command that reads blobs of registry images: without it they are read through the blob cache
 * (configured via `kirc system config` or the OS cache directory).
 */
internal class CacheOptions : OptionGroup(name = "Cache") {
    val noCache: Boolean by option("--no-cache", help = "Neither read blobs from nor add them to the local blob cache").flag()

    /** The blob cache, `null` with `--no-cache` or when disabled in [config] (or without a home directory). */
    fun cache(config: KircConfig = KircConfig()): DiskBlobCache? = usageErrors { config.blobCache(noCache) }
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
    val platforms: List<String> get() = splitPlatforms(rawPlatforms)

    fun toFilter(all: Boolean = false): PlatformFilter = usageErrors { platformFilter(platforms, all) }

    fun selectedPlatform(): Platform? = usageErrors { singlePlatform(platforms, singleFor) }

    /** The explicit `--platform`, else `config.platform` (after checking at most one `--platform` was given). */
    fun resolvedPlatform(config: KircConfig = KircConfig()): String? {
        val _ = selectedPlatform()
        return platforms.singleOrNull() ?: config.platform
    }

    /** The explicit `--platform` values, else `listOf(config.platform)` when [all] is false and `config.platform` is set. */
    fun resolvedPlatforms(all: Boolean, config: KircConfig = KircConfig()): List<String> =
        if (!all && platforms.isEmpty() && config.platform != null) listOf(config.platform) else platforms
}
