package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Registry
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.*

/**
 * One entry of the `auths` of a Docker `config.json`.
 *
 * Docker stores user name and password base64 encoded in the `auth` field; parsing decodes it (it wins over separate
 * `username` and `password` fields, like Docker), writing always encodes it again. [toString] never shows secrets.
 *
 * Empty strings are treated as missing values. A password needs a user name (the constructor throws an
 * [IllegalArgumentException] otherwise): Docker's `auth` field cannot hold a password alone.
 *
 * @property username the user name, `null` if none
 * @property password the password or personal access token, `null` if none
 * @property identityToken an OAuth2 refresh token (`identitytoken`), `null` if none
 * @property registryToken a bearer token sent to the registry as is (`registrytoken`), `null` if none
 * @property email the legacy `email` field, `null` if none
 */
public class AuthEntry(username: String?, password: String?, identityToken: String?, registryToken: String?, email: String?) {
    // Like Docker's omitempty fields, an empty string is the same as no value.
    public val username: String? = username?.ifEmpty { null }
    public val password: String? = password?.ifEmpty { null }
    public val identityToken: String? = identityToken?.ifEmpty { null }
    public val registryToken: String? = registryToken?.ifEmpty { null }
    public val email: String? = email?.ifEmpty { null }

    init {
        require(this.username != null || this.password == null) { "a password needs a user name" }
    }

    /** The `auth` field: base64 of `username:password`, `null` if both are empty. */
    public val auth: String?
        get() = if (username == null && password == null) {
            null
        } else {
            Base64.getEncoder().encodeToString("${username.orEmpty()}:${password.orEmpty()}".encodeToByteArray())
        }

    /**
     * The credentials of this entry like the Docker daemon uses them: a [registryToken] wins over an [identityToken],
     * which wins over [username] and [password]; [Credentials.Anonymous] if there is no user name.
     */
    public fun credentials(): Credentials = when {
        registryToken != null -> Credentials.RegistryToken(registryToken)
        identityToken != null -> Credentials.IdentityToken(username, identityToken)
        username != null -> Credentials.Basic(username, password.orEmpty())
        else -> Credentials.Anonymous
    }

    override fun equals(other: Any?): Boolean = other is AuthEntry && other.username == username &&
        other.password == password && other.identityToken == identityToken && other.registryToken == registryToken &&
        other.email == email

    override fun hashCode(): Int = listOf(username, password, identityToken, registryToken, email).hashCode()

    override fun toString(): String = buildList {
        username?.let { add("username=$it") }
        password?.let { add("password=****") }
        identityToken?.let { add("identityToken=****") }
        registryToken?.let { add("registryToken=****") }
        email?.let { add("email=$it") }
    }.joinToString(", ", "AuthEntry(", ")")

    public companion object {
        /**
         * The entry Docker writes for [credentials]: user name and password for [Credentials.Basic], the identity
         * token (and its user name) for [Credentials.IdentityToken], the registry token for
         * [Credentials.RegistryToken], an empty entry for [Credentials.Anonymous].
         *
         * @throws IllegalArgumentException for [Credentials.Basic] with an empty user name but a password
         */
        @JvmStatic
        public fun of(credentials: Credentials): AuthEntry = of(credentials, null)

        /** See [of]; with the legacy [email] field. */
        @JvmStatic
        public fun of(credentials: Credentials, email: String?): AuthEntry = when (credentials) {
            is Credentials.Basic -> AuthEntry(credentials.username, credentials.password, null, null, email)
            is Credentials.IdentityToken -> AuthEntry(credentials.username, null, credentials.token, null, email)
            is Credentials.RegistryToken -> AuthEntry(null, null, null, credentials.token, email)
            Credentials.Anonymous -> AuthEntry(null, null, null, null, email)
        }

        /**
         * Decodes a Docker `auth` field like Docker: base64 (line breaks ignored) of `username:password`, split at the
         * first `:` (so passwords may contain `:`), NUL characters trimmed from the password.
         *
         * @throws IllegalArgumentException if [auth] is not base64 or has no user name; the message contains no secret
         */
        internal fun decodeAuth(auth: String): DecodedAuth {
            val decoded = try {
                Base64.getDecoder().decode(auth.replace("\r", "").replace("\n", "")).decodeToString()
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("auth is not valid base64")
            }
            val username = decoded.substringBefore(':', missingDelimiterValue = "")
            require(username.isNotEmpty()) { "auth must be base64 of \"username:password\" with a non-empty user name" }
            return DecodedAuth(username, decoded.substringAfter(':').trim('\u0000'))
        }
    }

    /** User name and password of a decoded `auth` field. */
    internal data class DecodedAuth(val username: String, val password: String) {
        override fun toString(): String = "DecodedAuth($username, ****)"
    }
}

/**
 * A Docker client configuration (`~/.docker/config.json`), also the format of Kubernetes `kubernetes.io/dockerconfigjson`
 * secrets, Kaniko's `/kaniko/.docker/config.json`, `DOCKER_AUTH_CONFIG` and podman's `auth.json`.
 *
 * Reading ([parse], [load]) keeps the keys as they are in the file, ignores unknown fields of `auths` entries and keeps
 * all other top-level fields ([extra], e.g. `proxies` or `currentContext`) so they survive a rewrite. Writing
 * ([toJson], [write]) produces Docker's canonical form: `auth` base64 encoded, map keys sorted, `auths` first. The
 * [builder] normalizes the keys it adds like `docker login` stores them: Docker Hub (`docker.io`, `index.docker.io`,
 * `registry-1.docker.io`) as [DOCKER_HUB_KEY], every other registry as its host name (`https://ghcr.io/v2/` becomes
 * `ghcr.io`); keys already in the file ([toBuilder]) are kept as they are.
 *
 * [authEntry] and [credentialHelper] look up a registry exactly like the Docker CLI (`GetAuthConfig`); use
 * [DockerConfigCredentialProvider] to get the credentials, including those of credential helpers.
 *
 * Immutable and thread-safe. [toString] never shows secrets.
 *
 * @property auths the `auths` entries by key as found (`https://index.docker.io/v1/`, `ghcr.io`, `localhost:5000`, …)
 * @property credsStore the default credential helper (`credsStore`), `null` if none
 * @property credHelpers the credential helper per registry key (`credHelpers`)
 * @property extra the other top-level fields, kept as they are
 */
@Serializable(with = DockerConfig.Serializer::class)
public class DockerConfig private constructor(
    public val auths: Map<String, AuthEntry>,
    public val credsStore: String?,
    public val credHelpers: Map<String, String>,
    public val extra: Map<String, JsonElement>,
) {
    /**
     * The `auths` entry for [registry] like Docker's file store: the entry under [registryKey] exactly, otherwise the
     * first entry whose key's host name (scheme and path stripped, e.g. `http://host:5000/v2/` → `host:5000`) is the
     * registry. Host names are compared ignoring case, and Docker Hub under any of its host names matches every Hub key
     * (`docker.io` keys written by podman, `index.docker.io`, `registry-1.docker.io`), both beyond what Docker does. `null` if none.
     */
    public fun authEntry(registry: Registry): AuthEntry? =
        auths[registryKey(registry)] ?: auths.entries.firstOrNull { hostMatches(it.key, registry) }?.value

    /**
     * The name of the credential helper responsible for [registry], like Docker: `credHelpers` (the key found as in
     * [authEntry]), otherwise [credsStore]; `null` if credentials come from [auths]. An empty `credHelpers` value
     * explicitly selects [auths] for that registry even if [credsStore] is set.
     */
    public fun credentialHelper(registry: Registry): String? {
        val helper = credHelpers[registryKey(registry)] ?: credHelpers.entries.firstOrNull { hostMatches(it.key, registry) }?.value
        if (helper != null) return helper.ifEmpty { null }
        return credsStore?.ifEmpty { null }
    }

    /** Whether this configuration has neither `auths` entries nor credential helpers. */
    public val isEmpty: Boolean get() = auths.isEmpty() && credsStore.isNullOrEmpty() && credHelpers.isEmpty()

    /**
     * A builder with the content of this configuration. Existing `auths` and `credHelpers` keys are kept exactly as
     * they are (legacy spellings, podman's per-namespace keys like `quay.io/org`, keys without a host name), so a
     * rewrite changes only what is added or removed through the builder; only those keys are normalized.
     */
    public fun toBuilder(): Builder = Builder().also { builder ->
        builder.auths.putAll(auths)
        builder.credsStore(credsStore)
        builder.credHelpers.putAll(credHelpers)
        builder.extra.putAll(extra)
    }

    /** The canonical JSON, compact. */
    public fun toJson(): String = toJson(false)

    /** The canonical JSON, indented with tabs like Docker writes it if [pretty]. */
    public fun toJson(pretty: Boolean): String = (if (pretty) PRETTY else COMPACT).encodeToString(JsonObject.serializer(), toJsonObject())

    /** The canonical JSON as a JSON object. */
    public fun toJsonObject(): JsonObject = JsonObject(
        buildMap {
            put(AUTHS, JsonObject(auths.toSortedMap().mapValues { (_, entry) -> entry.toJson() }))
            credsStore?.let { put(CREDS_STORE, JsonPrimitive(it)) }
            if (credHelpers.isNotEmpty()) put(CRED_HELPERS, JsonObject(credHelpers.toSortedMap().mapValues { JsonPrimitive(it.value) }))
            extra.forEach { (key, value) -> if (key !in this) put(key, value) }
        },
    )

    /**
     * Writes the configuration to [path] atomically like Docker: to a temporary file next to it, then moved over
     * [path]. If [path] is a symbolic link, the end of its chain of links is replaced instead (also if that does not
     * exist yet), like Docker's `EvalSymlinks`. Where the file system supports POSIX
     * permissions, an existing file keeps its permissions and a new one is readable by the owner only. Creates missing
     * parent directories.
     *
     * @throws IOException if writing fails
     */
    @Throws(IOException::class)
    public fun write(path: Path) {
        val target = resolveLinks(path)
        Files.createDirectories(target.parent)
        val permissions = try {
            Files.getPosixFilePermissions(target)
        } catch (_: NoSuchFileException) {
            PosixFilePermissions.fromString("rw-------")
        } catch (_: UnsupportedOperationException) {
            null
        }
        val temp = if (permissions == null) {
            Files.createTempFile(target.parent, ".${target.fileName}", ".tmp")
        } else {
            Files.createTempFile(
                target.parent,
                ".${target.fileName}",
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
        }
        try {
            Files.write(temp, (toJson(true) + "\n").encodeToByteArray())
            // Set after creating: the attribute given to createTempFile is subject to the umask.
            if (permissions != null) Files.setPosixFilePermissions(temp, permissions)
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Follows the chain of symbolic links starting at [path] to its end, which need not exist. */
    private fun resolveLinks(path: Path): Path {
        var target = path.toAbsolutePath()
        repeat(MAX_SYMLINK_HOPS) {
            if (!Files.isSymbolicLink(target)) return target
            target = target.resolveSibling(Files.readSymbolicLink(target)).toAbsolutePath()
        }
        throw FileSystemException(path.toString(), null, "too many levels of symbolic links")
    }

    override fun equals(other: Any?): Boolean = other is DockerConfig && other.auths == auths &&
        other.credsStore == credsStore && other.credHelpers == credHelpers && other.extra == extra

    override fun hashCode(): Int = listOf(auths, credsStore, credHelpers, extra).hashCode()

    override fun toString(): String =
        "DockerConfig(auths=${auths.keys}, credsStore=$credsStore, credHelpers=$credHelpers, extra=${extra.keys})"

    /**
     * Builds a [DockerConfig] in canonical form; keys are normalized with [normalizeKey]. Not thread-safe.
     */
    public class Builder internal constructor() {
        internal val auths = LinkedHashMap<String, AuthEntry>()
        internal val credHelpers = LinkedHashMap<String, String>()
        private var credsStore: String? = null
        internal val extra = LinkedHashMap<String, JsonElement>()

        /** Stores [credentials] for [registry] (a registry name or a `config.json` key, normalized). */
        public fun auth(registry: String, credentials: Credentials): Builder = auth(registry, AuthEntry.of(credentials))

        /** Stores [credentials] for [registry]. */
        public fun auth(registry: Registry, credentials: Credentials): Builder = auth(registryKey(registry), credentials)

        /** Stores user name and password for [registry] (a registry name or a `config.json` key, normalized). */
        public fun auth(registry: String, username: String, password: String): Builder =
            auth(registry, Credentials.Basic(username, password))

        /** Stores [entry] for [registry] (a registry name or a `config.json` key, normalized). */
        public fun auth(registry: String, entry: AuthEntry): Builder = apply { auths[normalizeKey(registry)] = entry }

        /**
         * Removes the `auths` entries of [registry] (a registry name or a `config.json` key): the key itself and every
         * other spelling of the same host, ignoring case and treating every Docker Hub host name alike (`ghcr.io` also
         * removes `GHCR.io` and `https://ghcr.io/v2/`). Keys with a path below the host, such as podman's
         * per-namespace keys (`quay.io/org`), are kept unless [registry] is that key itself.
         */
        public fun removeAuth(registry: String): Builder = apply {
            auths.remove(registry)
            val host = trimmedHostname(registry)
            if (host.isEmpty()) return@apply
            val canonical = normalizeKey(registry)
            auths.keys.removeAll { key ->
                isHostKey(key) && trimmedHostname(key).isNotEmpty() && normalizeKey(key).equals(canonical, ignoreCase = true)
            }
        }

        /** Sets the default credential helper (`credsStore`, e.g. `desktop`), `null` for none. */
        public fun credsStore(helper: String?): Builder = apply { credsStore = helper }

        /** Uses credential helper [helper] (e.g. `ecr-login`) for [registry] (normalized). */
        public fun credHelper(registry: String, helper: String): Builder = apply { credHelpers[normalizeKey(registry)] = helper }

        /** Sets the top-level field [name] (e.g. `proxies`) to [value], `null` removes it. Ignored for known fields. */
        public fun extra(name: String, value: JsonElement?): Builder = apply {
            if (value == null) extra.remove(name) else extra[name] = value
        }

        /** Creates the [DockerConfig]. */
        public fun build(): DockerConfig =
            DockerConfig(auths.toMap(), credsStore, credHelpers.toMap(), extra.filterKeys { it !in KNOWN_FIELDS })
    }

    /** Reads and writes [DockerConfig] as JSON with kotlinx.serialization (JSON formats only). */
    internal object Serializer : KSerializer<DockerConfig> {
        override val descriptor: SerialDescriptor =
            SerialDescriptor("de.cmdjulian.kirc.docker.DockerConfig", JsonObject.serializer().descriptor)

        override fun deserialize(decoder: Decoder): DockerConfig {
            val json = decoder as? JsonDecoder ?: throw SerializationException("DockerConfig can only be read from JSON")
            val element = json.decodeJsonElement()
            return try {
                fromJson(element, "Docker config")
            } catch (e: CredentialsException) {
                throw SerializationException(e.message, e)
            }
        }

        override fun serialize(encoder: Encoder, value: DockerConfig) {
            val json = encoder as? JsonEncoder ?: throw SerializationException("DockerConfig can only be written as JSON")
            json.encodeJsonElement(value.toJsonObject())
        }
    }

    public companion object {
        /** The `config.json` key of Docker Hub. */
        public const val DOCKER_HUB_KEY: String = "https://index.docker.io/v1/"

        /** The environment variable with a whole `config.json` as JSON (Docker CLI 28+, GitLab CI, Testcontainers). */
        public const val DOCKER_AUTH_CONFIG: String = "DOCKER_AUTH_CONFIG"

        /** The environment variable naming the Docker configuration directory. */
        public const val DOCKER_CONFIG: String = "DOCKER_CONFIG"

        private const val AUTHS = "auths"
        private const val CREDS_STORE = "credsStore"
        private const val CRED_HELPERS = "credHelpers"
        private val KNOWN_FIELDS = setOf(AUTHS, CREDS_STORE, CRED_HELPERS)

        // Like Linux's MAXSYMLINKS.
        private const val MAX_SYMLINK_HOPS = 40
        private val HOSTNAME = Regex("^(?:https?://)?(?<host>[^/]*)")
        private val HUB_HOSTS = setOf("docker.io", "index.docker.io", Registry.DOCKER_HUB_API_HOST)
        private val COMPACT = Json
        private val EMPTY = DockerConfig(emptyMap(), null, emptyMap(), emptyMap())

        private val PRETTY = Json {
            prettyPrint = true
            prettyPrintIndent = "\t"
        }

        /** An empty configuration. */
        @JvmStatic
        public fun empty(): DockerConfig = EMPTY

        /** Returns a new, empty builder. */
        @JvmStatic
        public fun builder(): Builder = Builder()

        /** A configuration with [credentials] for [registry] (normalized like [Builder.auth]). */
        @JvmStatic
        public fun of(registry: String, credentials: Credentials): DockerConfig = Builder().auth(registry, credentials).build()

        /** A configuration with the credentials per registry (keys normalized like [Builder.auth]). */
        @JvmStatic
        public fun of(credentials: Map<String, Credentials>): DockerConfig =
            Builder().apply { credentials.forEach { (registry, it) -> auth(registry, it) } }.build()

        /**
         * The key Docker uses for [registry] in `auths`, `credHelpers` and towards credential helpers: [DOCKER_HUB_KEY]
         * for Docker Hub under any of its host names (`docker.io`, `index.docker.io`, `registry-1.docker.io`, in any
         * case), the registry name (host and port) otherwise.
         */
        @JvmStatic
        public fun registryKey(registry: Registry): String = if (isHub(registry)) DOCKER_HUB_KEY else registry.value

        /** Whether [registry] is Docker Hub under any of its host names, ignoring case, like [normalizeKey] sees it. */
        private fun isHub(registry: Registry): Boolean = registry.isDockerHub || registry.value.lowercase() in HUB_HOSTS

        /**
         * The canonical key for [key] (a registry name or any `config.json` key): [DOCKER_HUB_KEY] for Docker Hub host
         * names, otherwise the host name with scheme and path stripped like Docker's `ConvertToHostname`.
         *
         * @throws IllegalArgumentException if [key] has no host name
         */
        @JvmStatic
        public fun normalizeKey(key: String): String {
            val host = trimmedHostname(key)
            require(host.isNotEmpty()) { "not a registry: \"$key\"" }
            return if (host.lowercase() in HUB_HOSTS) DOCKER_HUB_KEY else host
        }

        /**
         * The [hostname] of [key] without surrounding whitespace, around the key and around the host name
         * (`"ghcr.io /v2/"`), so that normalizing a normalized key changes nothing.
         */
        private fun trimmedHostname(key: String): String = hostname(key.trim()).trim()

        /**
         * Whether [key] names a whole host: no path after the host name except a legacy API version (`/v1/`, `/v2`),
         * unlike podman's per-namespace keys (`quay.io/org`).
         */
        private fun isHostKey(key: String): Boolean {
            val trimmed = key.trim()
            val path = trimmed.substring(HOSTNAME.find(trimmed)!!.range.last + 1).trim().trimEnd('/')
            return path.isEmpty() || path == "/v1" || path == "/v2"
        }

        /** Docker's `ConvertToHostname`: strips `http://` or `https://` and everything from the first `/`. */
        internal fun hostname(key: String): String = HOSTNAME.find(key)!!.groups["host"]!!.value

        private fun hostMatches(key: String, registry: Registry): Boolean {
            val host = hostname(key)
            return if (isHub(registry)) host.lowercase() in HUB_HOSTS else host.equals(registry.value, ignoreCase = true)
        }

        /**
         * Parses a `config.json`.
         *
         * @throws CredentialsException if [json] is not a valid configuration (e.g. an `auth` field that is not
         *   base64); the message contains no secrets
         */
        @JvmStatic
        public fun parse(json: String): DockerConfig = parse(json, "Docker config")

        /** See [parse]. */
        @JvmStatic
        public fun parse(json: ByteArray): DockerConfig = parse(json.decodeToString())

        internal fun parse(json: String, source: String): DockerConfig {
            if (json.isBlank()) return EMPTY
            val element = try {
                Json.parseToJsonElement(json)
            } catch (_: SerializationException) {
                // The parser's message quotes the input, which may contain secrets.
                throw CredentialsException("$source is not valid JSON")
            }
            return fromJson(element, source)
        }

        /**
         * Reads the `config.json` at [path]; a missing file is an [empty] configuration, like Docker.
         *
         * @throws CredentialsException if the file cannot be read or is not a valid configuration
         */
        @JvmStatic
        public fun load(path: Path): DockerConfig = loadOrNull(path) ?: EMPTY

        internal fun loadOrNull(path: Path): DockerConfig? {
            val bytes = try {
                Files.readAllBytes(path)
            } catch (_: NoSuchFileException) {
                return null
            } catch (e: ClosedByInterruptException) {
                throw InterruptedException(e.message).apply { initCause(e) }
            } catch (e: IOException) {
                if (Thread.interrupted()) throw InterruptedException(e.message).apply { initCause(e) }
                throw CredentialsException("cannot read Docker config $path: $e", e)
            }
            return parse(bytes.decodeToString(), path.toString())
        }

        /**
         * The first configuration found for the process environment and the user's home directory, see [load] with
         * environment. Not merged: to look up credentials use [DockerConfigCredentialProvider]; to rewrite the file
         * use [load] with [configFile].
         */
        @JvmStatic
        public fun load(): DockerConfig = load(System.getenv(), userHome())

        /**
         * The first configuration found given [environment] and [homeDirectory]: the JSON of `DOCKER_AUTH_CONFIG` if
         * set, otherwise the file [configFile] (empty if it does not exist). The two are not merged, so this is neither
         * everything Docker looks up (Docker falls back from `DOCKER_AUTH_CONFIG` to the file for registries not in
         * it; use [DockerConfigCredentialProvider] for lookups) nor necessarily the file: to modify and rewrite
         * `config.json`, use `load(configFile(environment, homeDirectory))`, never this, or the content of
         * `DOCKER_AUTH_CONFIG` ends up in the file.
         *
         * @throws CredentialsException if the configuration is not valid
         */
        @JvmStatic
        public fun load(environment: Map<String, String>, homeDirectory: Path): DockerConfig {
            environment[DOCKER_AUTH_CONFIG]?.takeIf { it.isNotBlank() }?.let { return parse(it, DOCKER_AUTH_CONFIG) }
            return load(configFile(environment, homeDirectory))
        }

        /**
         * Where Docker reads `config.json` from, like the Docker CLI's `config.Dir()`: `$DOCKER_CONFIG/config.json` if
         * `DOCKER_CONFIG` is set (even if the file does not exist), otherwise `<homeDirectory>/.docker/config.json`.
         */
        @JvmStatic
        public fun configFile(environment: Map<String, String>, homeDirectory: Path): Path {
            val dir = environment[DOCKER_CONFIG]?.takeIf { it.isNotEmpty() }?.let { Path.of(it) } ?: homeDirectory.resolve(".docker")
            return dir.resolve("config.json")
        }

        /**
         * The podman / containers `auth.json` files in the order they are searched (`containers-auth.json(5)`):
         * `$REGISTRY_AUTH_FILE` alone if set, otherwise `$XDG_RUNTIME_DIR/containers/auth.json` (if
         * `XDG_RUNTIME_DIR` is set) and `$XDG_CONFIG_HOME/containers/auth.json` (`XDG_CONFIG_HOME` defaulting to
         * `<homeDirectory>/.config`).
         */
        @JvmStatic
        public fun containersAuthFiles(environment: Map<String, String>, homeDirectory: Path): List<Path> {
            environment["REGISTRY_AUTH_FILE"]?.takeIf { it.isNotEmpty() }?.let { return listOf(Path.of(it)) }
            return listOfNotNull(
                environment["XDG_RUNTIME_DIR"]?.takeIf { it.isNotEmpty() }?.let { Path.of(it, "containers", "auth.json") },
                (environment["XDG_CONFIG_HOME"]?.takeIf { it.isNotEmpty() }?.let { Path.of(it) } ?: homeDirectory.resolve(".config"))
                    .resolve("containers").resolve("auth.json"),
            )
        }

        internal fun userHome(): Path = Path.of(System.getProperty("user.home"))

        internal fun fromJson(element: JsonElement, source: String): DockerConfig {
            fun invalid(reason: String): Nothing = throw CredentialsException("invalid $source: $reason")
            val root = element as? JsonObject ?: invalid("not a JSON object")
            val authsKey = root.fieldKey(AUTHS)
            val credsStoreKey = root.fieldKey(CREDS_STORE)
            val credHelpersKey = root.fieldKey(CRED_HELPERS)
            val auths = when (val value = authsKey?.let { root[it] }) {
                null, JsonNull -> emptyMap()
                is JsonObject -> value.mapValues { (key, entry) -> authEntry(entry) { invalid("auths[\"$key\"]: $it") } }
                else -> invalid("auths is not an object")
            }
            val credsStore = credsStoreKey?.let { root[it] }?.let { string(it) { invalid("credsStore is not a string") } }
            val credHelpers = when (val value = credHelpersKey?.let { root[it] }) {
                null, JsonNull -> emptyMap()

                is JsonObject -> value.mapValues { (key, helper) ->
                    string(helper) { invalid("credHelpers[\"$key\"] is not a string") }.orEmpty()
                }

                else -> invalid("credHelpers is not an object")
            }
            val known = setOfNotNull(authsKey, credsStoreKey, credHelpersKey)
            return DockerConfig(auths, credsStore, credHelpers, root.filterKeys { it !in known })
        }

        private fun authEntry(element: JsonElement, invalid: (String) -> Nothing): AuthEntry {
            // Like Go, null decodes to an empty entry.
            if (element === JsonNull) return AuthEntry(null, null, null, null, null)
            val entry = element as? JsonObject ?: invalid("not an object")
            fun field(name: String) = entry.fieldKey(name)?.let { entry[it] }?.let { string(it) { invalid("$name is not a string") } }
            val separateUsername = field("username")
            val separatePassword = field("password")
            val decoded = field("auth")?.ifEmpty { null }?.let { auth ->
                try {
                    AuthEntry.decodeAuth(auth)
                } catch (e: IllegalArgumentException) {
                    invalid(e.message!!)
                }
            }
            // The auth field wins over the separate fields.
            val username = decoded?.username ?: separateUsername
            // A password without user name (separate fields only) is unusable, credentials() is anonymous; drop it.
            val password = if (username.isNullOrEmpty()) null else decoded?.password ?: separatePassword
            return AuthEntry(username, password, field("identitytoken"), field("registrytoken"), field("email"))
        }

        private fun string(element: JsonElement, invalid: () -> Nothing): String? = when {
            element === JsonNull -> null
            element is JsonPrimitive && element.isString -> element.content
            else -> invalid()
        }

        private fun AuthEntry.toJson(): JsonObject = JsonObject(
            buildMap {
                auth?.let { put("auth", JsonPrimitive(it)) }
                email?.let { put("email", JsonPrimitive(it)) }
                identityToken?.let { put("identitytoken", JsonPrimitive(it)) }
                registryToken?.let { put("registrytoken", JsonPrimitive(it)) }
            },
        )
    }
}

/** The key of field [name] like Go's `encoding/json` matches it: exactly, otherwise ignoring case. */
internal fun JsonObject.fieldKey(name: String): String? =
    if (name in this) name else keys.firstOrNull { it.equals(name, ignoreCase = true) }
