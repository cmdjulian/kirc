package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.cli.service.AuthSettings
import de.cmdjulian.kirc.cli.service.BlobCache
import de.cmdjulian.kirc.cli.service.CacheUse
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

    /** These options as the Clikt-free settings the operations take. */
    fun settings(): AuthSettings = AuthSettings(creds, username, password, noCreds, authfile)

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

/** The registry access of [auth] and [tls]. */
internal fun registryAccess(auth: AuthOptions, tls: TlsOptions): RegistryAccess = RegistryAccess(auth.settings(), tls.insecure)

/** The registry access of [auth] and [tls], reading and adding blobs through the blob cache of [cache]. */
internal fun registryAccess(auth: AuthOptions, tls: TlsOptions, cache: CacheOptions): RegistryAccess =
    registryAccess(auth, tls).copy(cache = cache.use())

/**
 * `--no-cache` of a command that reads blobs of registry images: without it they are read through the blob cache
 * (`$XDG_CACHE_HOME/kirc/blobs`, limited by `KIRC_CACHE_MAX`). The hidden `--cache-dir` moves the cache (tests).
 */
internal class CacheOptions : OptionGroup(name = "Cache") {
    val noCache: Boolean by option("--no-cache", help = "Neither read blobs from nor add them to the local blob cache").flag()
    private val cacheDir: Path? by option("--cache-dir", hidden = true, help = "Directory of the blob cache").path()

    /** The blob cache, `null` with `--no-cache` (or without a home directory). */
    fun cache(): BlobCache? = if (noCache) null else usageErrors { BlobCache.fromEnvironment(cacheDir) }

    /** How a read uses the cache: read it and, with [write], add downloaded blobs; `null` with `--no-cache`. */
    fun use(write: Boolean = true): CacheUse? = cache()?.let { CacheUse(it, write) }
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
}
