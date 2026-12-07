package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.kircLogger
import de.cmdjulian.kirc.model.Registry
import io.github.oshai.kotlinlogging.KLogger
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Credentials from Docker's configuration, looked up like the Docker CLI does:
 *
 * 1. `DOCKER_AUTH_CONFIG` (a whole `config.json` as JSON), then the `config.json` in `$DOCKER_CONFIG` or `~/.docker`
 *    for registries not in it (like Docker CLI 28+); then, if enabled with [Builder.containersAuth], podman's
 *    `auth.json` files ([DockerConfig.containersAuthFiles])
 * 2. within each configuration: the credential helper of the registry (`credHelpers`, then `credsStore`), otherwise
 *    the `auths` entry ([DockerConfig.authEntry]); a helper without credentials for the registry means anonymous
 * 3. the first configuration with credentials wins, [Credentials.Anonymous] if none has any
 *
 * Like the Docker CLI, a credential helper that is not installed, fails or times out is ignored and the `auths` entry
 * used instead (logged as a warning on the SLF4J logger `de.cmdjulian.kirc.docker`);
 * [Builder.failOnHelperError] makes it throw a [CredentialsException] instead. A malformed configuration always
 * throws.
 *
 * Nothing is read before the first lookup. Without [Builder.cacheTtl] every lookup reads the configuration again (and
 * runs the helper), so a later `docker login` is seen; kirc's clients ask once per registry and again only after the
 * registry rejected the credentials. With a TTL, configuration and results are reused for that long; [reload] drops
 * them early.
 *
 * Thread-safe. Create it with [create], [builder] or `CredentialProvider.dockerConfig()`.
 */
public class DockerConfigCredentialProvider private constructor(builder: Builder) : CredentialProvider {
    private val environment: Map<String, String> = builder.environment.toMap()
    private val homeDirectory: Path = builder.homeDirectory
    private val configFile: Path? = builder.configFile
    private val config: DockerConfig? = builder.config
    private val containersAuth: Boolean = builder.containersAuth
    private val helperSearchPath: String? = builder.helperSearchPath ?: environment.getIgnoringCase("PATH")
    private val helperPathExt: String? = environment.getIgnoringCase("PATHEXT")
    private val helperWindows: Boolean? = builder.helperWindows
    private val helperTimeout: Duration = builder.helperTimeout
    private val failOnHelperError: Boolean = builder.failOnHelperError
    private val cacheTtl: Duration? = builder.cacheTtl
    private val clock: Clock = builder.clock

    private class Expiring<T>(val value: T, val until: Instant)

    private val generation = AtomicLong()

    // Never null: reload() stores a new expired entry, so a lookup that saw the cache before it cannot cache over it.
    private val configs = AtomicReference(expiredConfigs())
    private val results = ConcurrentHashMap<Registry, Expiring<Credentials>>()

    /** For tests: runs in [configs] right before freshly read configurations are cached. */
    internal var beforeCachingConfigs: () -> Unit = {}

    @Throws(InterruptedException::class)
    override fun credentials(registry: Registry): Credentials {
        if (cacheTtl == null) return lookup(configs(), registry)
        val gen = generation.get()
        val now = clock.instant()
        results[registry]?.takeIf { now < it.until }?.let { return it.value }
        val found = lookup(configs(), registry)
        results.compute(registry) { _, existing ->
            if (generation.get() == gen) Expiring(found, expiry(now, cacheTtl)) else existing
        }
        return found
    }

    /**
     * The configurations in the order they are searched, read now (or taken from the cache), missing files left out.
     *
     * @throws CredentialsException if a configuration is malformed
     */
    public fun configs(): List<DockerConfig> {
        if (cacheTtl == null) return read()
        val now = clock.instant()
        val current = configs.get()
        if (now < current.until) return current.value
        val read = read()
        beforeCachingConfigs()
        // fails if reload() ran since `current` was taken, so the stale read is not cached
        configs.compareAndSet(current, Expiring(read, expiry(now, cacheTtl)))
        return read
    }

    /** Drops cached configurations and results, so the next lookup reads everything again. */
    public fun reload() {
        generation.incrementAndGet()
        configs.set(expiredConfigs())
        results.clear()
    }

    /** [now] plus [ttl], saturated at [Instant.MAX] so a huge TTL (like `ChronoUnit.FOREVER`) caches for good. */
    private fun expiry(now: Instant, ttl: Duration): Instant = if (ttl >= Duration.between(now, Instant.MAX)) Instant.MAX else now.plus(ttl)

    private fun expiredConfigs(): Expiring<List<DockerConfig>> = Expiring(emptyList(), Instant.MIN)

    override fun toString(): String =
        "DockerConfigCredentialProvider(" + (config?.let { "static" } ?: configFile?.toString() ?: "default") + ")"

    private fun read(): List<DockerConfig> {
        config?.let { return listOf(it) }
        configFile?.let { return listOfNotNull(DockerConfig.loadOrNull(it)) }
        return buildList {
            environment[DockerConfig.DOCKER_AUTH_CONFIG]?.takeIf { it.isNotBlank() }?.let {
                add(DockerConfig.parse(it, DockerConfig.DOCKER_AUTH_CONFIG))
            }
            DockerConfig.loadOrNull(DockerConfig.configFile(environment, homeDirectory))?.let(::add)
            if (containersAuth) {
                DockerConfig.containersAuthFiles(environment, homeDirectory).forEach { path -> DockerConfig.loadOrNull(path)?.let(::add) }
            }
        }
    }

    private fun lookup(configs: List<DockerConfig>, registry: Registry): Credentials =
        configs.asSequence().map { lookup(it, registry) }.firstOrNull { it != Credentials.Anonymous } ?: Credentials.Anonymous

    private fun lookup(config: DockerConfig, registry: Registry): Credentials {
        val fromFile = config.authEntry(registry)?.credentials() ?: Credentials.Anonymous
        val name = config.credentialHelper(registry) ?: return fromFile
        val key = DockerConfig.registryKey(registry)
        return try {
            val helper = CredentialHelper.builder(name).timeout(helperTimeout).apply {
                // Without a PATH in the environment the helper keeps its default, the PATH of this process.
                helperSearchPath?.let(::searchPath)
                helperPathExt?.let { windows(windows, it) }
                helperWindows?.let { windows(it, pathExt) }
            }.build()
            if (!helper.isInstalled()) throw CredentialsException("credential helper ${helper.program} not found in the search path")
            helper.get(key)
        } catch (e: IllegalArgumentException) {
            helperFailed(CredentialsException("invalid credential helper name in Docker config: \"$name\"", e), registry, fromFile)
        } catch (e: CredentialsException) {
            helperFailed(e, registry, fromFile)
        }
    }

    private fun helperFailed(e: CredentialsException, registry: Registry, fallback: Credentials): Credentials {
        if (failOnHelperError) throw e
        LOGGER.warn { "ignoring credential helper for $registry: ${e.message}" }
        return fallback
    }

    /** Configures a [DockerConfigCredentialProvider]. Not thread-safe. */
    public class Builder internal constructor() {
        internal var environment: Map<String, String> = System.getenv()
        internal var homeDirectory: Path = DockerConfig.userHome()
        internal var configFile: Path? = null
        internal var config: DockerConfig? = null
        internal var containersAuth = false
        internal var helperSearchPath: String? = null
        internal var helperWindows: Boolean? = null
        internal var helperTimeout: Duration = CredentialHelper.DEFAULT_TIMEOUT
        internal var failOnHelperError = false
        internal var cacheTtl: Duration? = null
        internal var clock: Clock = Clock.systemUTC()

        /**
         * The environment variables to use instead of the process environment for finding configurations
         * (`DOCKER_AUTH_CONFIG`, `DOCKER_CONFIG`, `REGISTRY_AUTH_FILE`, `XDG_RUNTIME_DIR`, `XDG_CONFIG_HOME`) and
         * credential helpers (`PATH` and `PATHEXT`, names ignoring case like Windows; without `PATH` the process's is
         * used). Credential helpers themselves always run with the environment of this process.
         */
        public fun environment(environment: Map<String, String>): Builder = apply { this.environment = environment.toMap() }

        /** The home directory to use instead of `user.home`. */
        public fun homeDirectory(directory: Path): Builder = apply { homeDirectory = directory }

        /** Reads only this `config.json` (a missing file means no credentials) instead of the default locations. */
        public fun configFile(path: Path): Builder = apply { configFile = path }

        /** Uses only [config] instead of reading files; its credential helpers still run. */
        public fun config(config: DockerConfig): Builder = apply { this.config = config }

        /** Also searches podman's `auth.json` files after Docker's configuration; off by default. */
        public fun containersAuth(enabled: Boolean): Builder = apply { containersAuth = enabled }

        /** The directories to look for credential helpers in, separated like `PATH`; `PATH` of [environment] by default. */
        public fun helperSearchPath(path: String?): Builder = apply { helperSearchPath = path }

        /** How long a credential helper may run; 30 seconds by default. */
        public fun helperTimeout(timeout: Duration): Builder = apply {
            require(!timeout.isNegative && !timeout.isZero) { "timeout must be positive: $timeout" }
            helperTimeout = timeout
        }

        /** Throw a [CredentialsException] if a credential helper is missing or fails, instead of ignoring it like Docker. */
        public fun failOnHelperError(fail: Boolean): Builder = apply { failOnHelperError = fail }

        /**
         * Reuses configuration and results for [ttl]; `null` (the default) reads everything on every lookup. A TTL too
         * large to add to the current time (like `ChronoUnit.FOREVER.duration`) caches until [reload].
         */
        public fun cacheTtl(ttl: Duration?): Builder = apply {
            require(ttl == null || !ttl.isNegative) { "ttl must not be negative: $ttl" }
            cacheTtl = ttl
        }

        internal fun clock(clock: Clock): Builder = apply { this.clock = clock }

        /** For tests: look credential helpers up like on Windows or not, instead of like the current OS. */
        internal fun helperWindows(windows: Boolean): Builder = apply { helperWindows = windows }

        /** Creates the provider. */
        public fun build(): DockerConfigCredentialProvider = DockerConfigCredentialProvider(this)
    }

    public companion object {
        private fun Map<String, String>.getIgnoringCase(name: String): String? =
            get(name) ?: entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        private val LOGGER: KLogger = kircLogger("de.cmdjulian.kirc.docker")

        /** A provider for the default locations of this process, see the class documentation. */
        @JvmStatic
        public fun create(): DockerConfigCredentialProvider = Builder().build()

        /** Returns a new builder. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}
