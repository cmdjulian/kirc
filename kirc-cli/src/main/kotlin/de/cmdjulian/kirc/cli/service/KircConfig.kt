package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.DiveLimits
import de.cmdjulian.kirc.cli.supplychain.nvd.NvdCache
import de.cmdjulian.kirc.cli.supplychain.nvd.NvdClient
import de.cmdjulian.kirc.cli.supplychain.osv.OsvClient
import de.cmdjulian.kirc.model.Platform
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Environment variable that overrides `config.json` with inline JSON (`{...}`) or a file path. */
internal const val CONFIG_ENV: String = "KIRC_CONFIG"

/** Persistent user configuration stored in `config.json`. Only customized keys are written. */
@Serializable
internal data class KircConfig(
    val platform: String? = null,
    val parallelism: Int? = null,
    val authfile: String? = null,
    val insecureRegistries: List<String>? = null,
    val cache: CacheSettings? = null,
    val dive: DiveSettings? = null,
    val scan: ScanSettings? = null,
) {
    /** Effective parallelism (configured value, else [DEFAULT_PARALLELISM]). */
    fun effectiveParallelism(): Int = parallelism ?: DEFAULT_PARALLELISM

    /** Effective `dive.maxEntries` limit. */
    fun effectiveMaxEntries(): Long = dive?.maxEntries ?: DiveLimits.DEFAULT_MAX_ENTRIES

    /** Effective `dive.maxPathLength` limit. */
    fun effectiveMaxPathLength(): Int = dive?.maxPathLength ?: DiveLimits.DEFAULT_MAX_PATH_LENGTH

    /** Effective `cache.enabled` setting (defaults to `true`). */
    fun isCacheEnabled(): Boolean = cache?.enabled ?: true

    /** Effective `cache.registryCopy` setting (defaults to `false`). */
    fun isCacheRegistryCopy(): Boolean = cache?.registryCopy ?: false

    /** Effective `cache.max` in bytes. */
    fun effectiveCacheMaxBytes(): Long =
        cache?.max?.let { parseCacheSize(it) ?: throw InvalidRequestException("invalid cache.max: $it") } ?: DEFAULT_CACHE_MAX_BYTES

    /** Builds the [DiskBlobCache] for this configuration, or `null` if disabled or no home directory exists. */
    fun blobCache(noCache: Boolean = false): DiskBlobCache? {
        if (noCache || !isCacheEnabled()) return null
        val dir = cache?.dir?.let { Path.of(it) } ?: DiskBlobCache.defaultRoot() ?: return null
        return DiskBlobCache(dir, effectiveCacheMaxBytes())
    }

    /** Validates every configured value; throws [InvalidRequestException] on the first invalid setting. */
    fun validate(source: String = "config"): KircConfig = apply {
        platform?.let { validateKnownPlatform(it, source) }
        if (parallelism != null && parallelism < 1) {
            throw InvalidRequestException("$source: parallelism must be at least 1, got $parallelism")
        }
        if (authfile != null) validateFilePath(authfile, "$source: authfile")
        insecureRegistries?.forEach { host -> validateRegistryHost(host, "$source: insecureRegistries") }
        cache?.validate(source)
        dive?.validate(source)
        scan?.validate(source)
    }

    @Serializable
    internal data class CacheSettings(
        val enabled: Boolean? = null,
        val max: String? = null,
        val dir: String? = null,
        val registryCopy: Boolean? = null,
    ) {
        fun validate(source: String) {
            if (max != null && parseCacheSize(max) == null) {
                throw InvalidRequestException("$source: invalid cache.max '$max', use e.g. 500M, 20G or 0")
            }
            if (dir != null) validateDirPath(dir, "$source: cache.dir")
        }

        fun normalized(): CacheSettings? = if (listOf(enabled, max, dir, registryCopy).all { it == null }) null else this
    }

    @Serializable
    internal data class DiveSettings(val maxEntries: Long? = null, val maxPathLength: Int? = null) {
        fun validate(source: String) {
            if (maxEntries != null && maxEntries < 1) {
                throw InvalidRequestException("$source: dive.maxEntries must be at least 1, got $maxEntries")
            }
            if (maxPathLength != null && maxPathLength < 1) {
                throw InvalidRequestException("$source: dive.maxPathLength must be at least 1, got $maxPathLength")
            }
        }

        fun normalized(): DiveSettings? = if (maxEntries == null && maxPathLength == null) null else this
    }

    @Serializable
    internal data class ScanSettings(
        val nvdApiKey: String? = null,
        val osvUrl: String? = null,
        val nvdUrl: String? = null,
        val nvdCacheDir: String? = null,
    ) {
        fun validate(source: String) {
            if (nvdApiKey != null && nvdApiKey.isBlank()) {
                throw InvalidRequestException("$source: scan.nvdApiKey must not be blank")
            }
            osvUrl?.let { validateHttpUrl(it, "$source: scan.osvUrl") }
            nvdUrl?.let { validateHttpUrl(it, "$source: scan.nvdUrl") }
            if (nvdCacheDir != null) validateDirPath(nvdCacheDir, "$source: scan.nvdCacheDir")
        }

        fun normalized(): ScanSettings? = if (listOf(nvdApiKey, osvUrl, nvdUrl, nvdCacheDir).all { it == null }) null else this
    }
}

/** One entry in the `config` key table: its dot-separated [name], description, secret flag, and accessors. */
internal data class ConfigKeySpec(
    val name: String,
    val description: String,
    val defaultText: String,
    val secret: Boolean = false,
    val configuredValue: (KircConfig) -> String?,
    val effectiveValue: (KircConfig) -> String,
    val set: (KircConfig, String) -> KircConfig,
    val unset: (KircConfig) -> KircConfig,
)

/** All supported `kirc system config` keys in display order. */
internal object KircConfigKeys {
    val all: List<ConfigKeySpec> = listOf(
        ConfigKeySpec(
            name = "platform",
            description = "Default target platform (os/arch[/variant]) when --platform is omitted",
            defaultText = "current platform",
            configuredValue = { it.platform },
            effectiveValue = { it.platform ?: "current platform" },
            set = { cfg, raw ->
                val normalized = validateKnownPlatform(raw.trim(), "platform").formatAll()
                cfg.copy(platform = normalized)
            },
            unset = { it.copy(platform = null) },
        ),
        ConfigKeySpec(
            name = "parallelism",
            description = "Concurrent layer downloads and registry requests",
            defaultText = DEFAULT_PARALLELISM.toString(),
            configuredValue = { it.parallelism?.toString() },
            effectiveValue = { it.effectiveParallelism().toString() },
            set = { cfg, raw ->
                val n = raw.trim().toIntOrNull()?.takeIf { it >= 1 }
                    ?: throw InvalidRequestException("parallelism must be an integer >= 1, got '$raw'")
                cfg.copy(parallelism = n)
            },
            unset = { it.copy(parallelism = null) },
        ),
        ConfigKeySpec(
            name = "authfile",
            description = "Default path to Docker/containers auth file",
            defaultText = "Docker config / containers auth",
            configuredValue = { it.authfile },
            effectiveValue = { it.authfile ?: "Docker config / containers auth" },
            set = { cfg, raw ->
                val trimmed = raw.trim()
                validateFilePath(trimmed, "authfile")
                cfg.copy(authfile = trimmed)
            },
            unset = { it.copy(authfile = null) },
        ),
        ConfigKeySpec(
            name = "insecureRegistries",
            description = "Comma-separated registries allowing HTTP or unverified TLS",
            defaultText = "(none)",
            configuredValue = { it.insecureRegistries?.joinToString(",") },
            effectiveValue = { it.insecureRegistries?.takeIf { list -> list.isNotEmpty() }?.joinToString(",") ?: "(none)" },
            set = { cfg, raw ->
                val hosts = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (hosts.isEmpty()) {
                    throw InvalidRequestException("insecureRegistries requires at least one registry host (use unset to clear)")
                }
                hosts.forEach { validateRegistryHost(it, "insecureRegistries") }
                cfg.copy(insecureRegistries = hosts)
            },
            unset = { it.copy(insecureRegistries = null) },
        ),
        ConfigKeySpec(
            name = "cache.enabled",
            description = "Whether registry layer/config reads use the local blob cache",
            defaultText = "true",
            configuredValue = { it.cache?.enabled?.toString() },
            effectiveValue = { it.isCacheEnabled().toString() },
            set = { cfg, raw ->
                val flag = parseBoolean(raw, "cache.enabled")
                val cache = (cfg.cache ?: KircConfig.CacheSettings()).copy(enabled = flag)
                cfg.copy(cache = cache)
            },
            unset = { cfg -> cfg.copy(cache = cfg.cache?.copy(enabled = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "cache.max",
            description = "Maximum local blob cache size (e.g. 500M, 20G, 0)",
            defaultText = "10G",
            configuredValue = { it.cache?.max },
            effectiveValue = { it.cache?.max ?: "10G" },
            set = { cfg, raw ->
                val trimmed = raw.trim()
                if (parseCacheSize(trimmed) == null) {
                    throw InvalidRequestException("cache.max '$raw' is not a valid size, use e.g. 500M, 20G or 0")
                }
                val cache = (cfg.cache ?: KircConfig.CacheSettings()).copy(max = trimmed)
                cfg.copy(cache = cache)
            },
            unset = { cfg -> cfg.copy(cache = cfg.cache?.copy(max = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "cache.dir",
            description = "Directory of the local blob cache",
            defaultText = DiskBlobCache.defaultRoot()?.toString() ?: "(none)",
            configuredValue = { it.cache?.dir },
            effectiveValue = { it.cache?.dir ?: DiskBlobCache.defaultRoot()?.toString() ?: "(none)" },
            set = { cfg, raw ->
                val trimmed = raw.trim()
                validateDirPath(trimmed, "cache.dir")
                val cache = (cfg.cache ?: KircConfig.CacheSettings()).copy(dir = trimmed)
                cfg.copy(cache = cache)
            },
            unset = { cfg -> cfg.copy(cache = cfg.cache?.copy(dir = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "cache.registryCopy",
            description = "Add downloaded blobs to the cache during registry-to-registry copy",
            defaultText = "false",
            configuredValue = { it.cache?.registryCopy?.toString() },
            effectiveValue = { it.isCacheRegistryCopy().toString() },
            set = { cfg, raw ->
                val flag = parseBoolean(raw, "cache.registryCopy")
                val cache = (cfg.cache ?: KircConfig.CacheSettings()).copy(registryCopy = flag)
                cfg.copy(cache = cache)
            },
            unset = { cfg -> cfg.copy(cache = cfg.cache?.copy(registryCopy = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "dive.maxEntries",
            description = "Maximum total layer entries allowed in dive/diff",
            defaultText = DiveLimits.DEFAULT_MAX_ENTRIES.toString(),
            configuredValue = { it.dive?.maxEntries?.toString() },
            effectiveValue = { it.effectiveMaxEntries().toString() },
            set = { cfg, raw ->
                val n = raw.trim().toLongOrNull()?.takeIf { it >= 1 }
                    ?: throw InvalidRequestException("dive.maxEntries must be an integer >= 1, got '$raw'")
                val dive = (cfg.dive ?: KircConfig.DiveSettings()).copy(maxEntries = n)
                cfg.copy(dive = dive)
            },
            unset = { cfg -> cfg.copy(dive = cfg.dive?.copy(maxEntries = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "dive.maxPathLength",
            description = "Maximum entry path or symlink target length in dive/diff",
            defaultText = DiveLimits.DEFAULT_MAX_PATH_LENGTH.toString(),
            configuredValue = { it.dive?.maxPathLength?.toString() },
            effectiveValue = { it.effectiveMaxPathLength().toString() },
            set = { cfg, raw ->
                val n = raw.trim().toIntOrNull()?.takeIf { it >= 1 }
                    ?: throw InvalidRequestException("dive.maxPathLength must be an integer >= 1, got '$raw'")
                val dive = (cfg.dive ?: KircConfig.DiveSettings()).copy(maxPathLength = n)
                cfg.copy(dive = dive)
            },
            unset = { cfg -> cfg.copy(dive = cfg.dive?.copy(maxPathLength = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "scan.nvdApiKey",
            description = "NVD API key for higher vulnerability scan rate limits",
            defaultText = "(unset)",
            secret = true,
            configuredValue = { it.scan?.nvdApiKey },
            effectiveValue = { it.scan?.nvdApiKey ?: "(unset)" },
            set = { cfg, raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) throw InvalidRequestException("scan.nvdApiKey must not be blank")
                val scan = (cfg.scan ?: KircConfig.ScanSettings()).copy(nvdApiKey = trimmed)
                cfg.copy(scan = scan)
            },
            unset = { cfg -> cfg.copy(scan = cfg.scan?.copy(nvdApiKey = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "scan.osvUrl",
            description = "Base URL of the OSV API used by scan",
            defaultText = OsvClient.DEFAULT_BASE_URL.toString(),
            configuredValue = { it.scan?.osvUrl },
            effectiveValue = { it.scan?.osvUrl ?: OsvClient.DEFAULT_BASE_URL.toString() },
            set = { cfg, raw ->
                val trimmed = raw.trim()
                validateHttpUrl(trimmed, "scan.osvUrl")
                val scan = (cfg.scan ?: KircConfig.ScanSettings()).copy(osvUrl = trimmed)
                cfg.copy(scan = scan)
            },
            unset = { cfg -> cfg.copy(scan = cfg.scan?.copy(osvUrl = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "scan.nvdUrl",
            description = "URL of the NVD CVE API used by scan",
            defaultText = NvdClient.DEFAULT_BASE_URL.toString(),
            configuredValue = { it.scan?.nvdUrl },
            effectiveValue = { it.scan?.nvdUrl ?: NvdClient.DEFAULT_BASE_URL.toString() },
            set = { cfg, raw ->
                val trimmed = raw.trim()
                validateHttpUrl(trimmed, "scan.nvdUrl")
                val scan = (cfg.scan ?: KircConfig.ScanSettings()).copy(nvdUrl = trimmed)
                cfg.copy(scan = scan)
            },
            unset = { cfg -> cfg.copy(scan = cfg.scan?.copy(nvdUrl = null)?.normalized()) },
        ),
        ConfigKeySpec(
            name = "scan.nvdCacheDir",
            description = "Directory where NVD vulnerability responses are cached",
            defaultText = NvdCache.defaultDir()?.toString() ?: "(none)",
            configuredValue = { it.scan?.nvdCacheDir },
            effectiveValue = { it.scan?.nvdCacheDir ?: NvdCache.defaultDir()?.toString() ?: "(none)" },
            set = { cfg, raw ->
                val trimmed = raw.trim()
                validateDirPath(trimmed, "scan.nvdCacheDir")
                val scan = (cfg.scan ?: KircConfig.ScanSettings()).copy(nvdCacheDir = trimmed)
                cfg.copy(scan = scan)
            },
            unset = { cfg -> cfg.copy(scan = cfg.scan?.copy(nvdCacheDir = null)?.normalized()) },
        ),
    )

    private val byName: Map<String, ConfigKeySpec> = all.associateBy { it.name }

    /** Looks up [name]; throws [InvalidRequestException] listing valid keys if unknown. */
    fun require(name: String): ConfigKeySpec = byName[name]
        ?: throw InvalidRequestException("unknown configuration key '$name' (valid keys: ${all.joinToString { it.name }})")
}

/** Loads and writes [KircConfig] without creating `config.json` on read. */
internal object KircConfigStore {
    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        prettyPrint = true
        encodeDefaults = false
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    /**
     * Reads configuration from [path] when given, else from [CONFIG_ENV] (inline JSON `{...}` or a file path), else
     * from [defaultConfigFile]. When the target file does not exist, returns an empty [KircConfig] without creating
     * anything on disk.
     */
    fun load(path: Path? = null, env: Map<String, String> = System.getenv()): KircConfig {
        if (path != null) return loadForEdit(path).validate(path.toString())
        val override = env[CONFIG_ENV]?.takeIf { it.isNotBlank() }?.trim()
        if (override != null) {
            if (override.startsWith("{")) return decodeAndValidate(override, CONFIG_ENV)
            val envPath = Path.of(override)
            return loadForEdit(envPath).validate(envPath.toString())
        }
        val resolved = defaultConfigFile(env)
        return loadForEdit(resolved).validate(resolved?.toString() ?: "config")
    }

    /**
     * Reads [path] without validating stored values, so `set`/`unset` can repair an invalid setting.
     */
    fun loadForEdit(path: Path? = defaultConfigFile()): KircConfig {
        if (path == null || !Files.exists(path)) return KircConfig()
        val raw = try {
            Files.readString(path)
        } catch (e: IOException) {
            throw InvalidRequestException("cannot read configuration file $path: ${e.message}").apply { initCause(e) }
        }
        return decode(raw, "configuration file $path")
    }

    private fun decode(raw: String, source: String): KircConfig = try {
        json.decodeFromString(KircConfig.serializer(), raw)
    } catch (e: SerializationException) {
        throw InvalidRequestException("invalid JSON in $source: ${e.message}").apply { initCause(e) }
    }

    private fun decodeAndValidate(raw: String, source: String): KircConfig = decode(raw, source).validate(source)

    /** Writes [config] atomically to [path], creating parent directories if needed. */
    fun save(config: KircConfig, path: Path) {
        val normalized = config.copy(
            cache = config.cache?.normalized(),
            dive = config.dive?.normalized(),
            scan = config.scan?.normalized(),
        )
        normalized.validate(path.toString())
        val content = json.encodeToString(KircConfig.serializer(), normalized) + "\n"
        writeAtomically(path, content)
    }

    /** Creates an empty configuration file at [path]; fails unless [force] when it already exists. */
    fun init(path: Path, force: Boolean = false) {
        if (Files.exists(path) && !force) {
            throw InvalidRequestException("configuration file already exists: $path (use --force to overwrite)")
        }
        save(KircConfig(), path)
    }

    private fun writeAtomically(target: Path, content: String) {
        val absolute = target.toAbsolutePath()
        Files.createDirectories(absolute.parent)
        val temp = Files.createTempFile(absolute.parent, ".config.", ".tmp")
        try {
            Files.writeString(temp, content)
            try {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}

private fun parseBoolean(raw: String, key: String): Boolean = when (raw.trim().lowercase()) {
    "true" -> true
    "false" -> false
    else -> throw InvalidRequestException("$key must be true or false, got '$raw'")
}

private val KNOWN_OS = setOf(
    "aix", "android", "darwin", "dragonfly", "freebsd", "hurd", "illumos", "ios", "js", "linux", "nacl", "netbsd",
    "openbsd", "plan9", "solaris", "windows", "zos",
)

private val KNOWN_ARCH = setOf(
    "386", "amd64", "amd64p32", "arm", "armbe", "arm64", "arm64be", "ppc64", "ppc64le", "loong64", "mips", "mipsle",
    "mips64", "mips64le", "mips64p32", "mips64p32le", "ppc", "riscv", "riscv64", "s390", "s390x", "sparc",
    "sparc64", "wasm",
)

private fun validateKnownPlatform(raw: String, source: String): Platform {
    val parsed = try {
        parsePlatform(raw)
    } catch (e: InvalidRequestException) {
        throw InvalidRequestException("$source: invalid platform '$raw': ${e.message}").apply { initCause(e) }
    }
    if (parsed.os !in KNOWN_OS) {
        throw InvalidRequestException("$source: unknown OS '${parsed.os}' in platform '$raw'")
    }
    if (parsed.architecture !in KNOWN_ARCH) {
        throw InvalidRequestException("$source: unknown architecture '${parsed.architecture}' in platform '$raw'")
    }
    return parsed
}

private fun validateFilePath(raw: String, name: String) {
    if (raw.isBlank()) throw InvalidRequestException("$name must not be blank")
    if (Files.isDirectory(Path.of(raw))) throw InvalidRequestException("$name '$raw' is a directory")
}

private fun validateDirPath(raw: String, name: String) {
    if (raw.isBlank()) throw InvalidRequestException("$name must not be blank")
    if (Files.isRegularFile(Path.of(raw))) throw InvalidRequestException("$name '$raw' is a file, expected a directory")
}

private fun validateRegistryHost(raw: String, name: String) {
    if (raw.isBlank() || raw.any(Char::isWhitespace)) {
        throw InvalidRequestException("$name entry '$raw' must be a registry host[:port] without whitespace")
    }
    if ("://" in raw || '/' in raw) {
        throw InvalidRequestException("$name entry '$raw' must be a registry host[:port] without scheme or path")
    }
    val uri = runCatching { URI.create("https://$raw") }.getOrNull()
    if (uri == null || uri.host.isNullOrBlank()) {
        throw InvalidRequestException("$name entry '$raw' is not a valid registry host")
    }
}

private fun validateHttpUrl(raw: String, name: String) {
    val uri = runCatching { URI.create(raw) }.getOrNull()
        ?: throw InvalidRequestException("$name is not a valid URL: '$raw'")
    val scheme = uri.scheme?.lowercase()
    if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
        throw InvalidRequestException("$name must be an http(s) URL with a host, got '$raw'")
    }
}
