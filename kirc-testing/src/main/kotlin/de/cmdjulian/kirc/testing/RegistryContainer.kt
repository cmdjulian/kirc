package de.cmdjulian.kirc.testing

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.security.SecureRandom

/**
 * A container registry for tests ([CNCF distribution](https://distribution.github.io/distribution/), `registry:3` by
 * default, `registry:2` works the same), with one of three [Auth] modes:
 *
 * - [Auth.ANONYMOUS]: no authentication (default)
 * - [Auth.BASIC]: HTTP Basic against an htpasswd file generated at start from the [users][withUser]
 * - [Auth.TOKEN]: Bearer tokens from a second container running `cesanta/docker_auth` with the same users; its signing
 *   key and certificate are generated at start. Tokens name the key the way the registry version expects (libtrust key
 *   ID for `registry:2`, JWK thumbprint for others, see [withLegacyTokenKeyId]).
 *
 * Every user may push and pull everything. Without a configured user, the authenticated modes have one user
 * [DEFAULT_USERNAME] with a random password ([username], [password]). Storage is a tmpfs inside the container, deletes
 * are enabled.
 *
 * Once started, [endpoint] is the `host:port` to use in image references (served over plain HTTP), and [client]
 * creates a [RegistryClient] that reaches it with the credentials of the first user:
 *
 * ```kotlin
 * @Container
 * val registry = RegistryContainer().withTokenAuth()
 *
 * @Test
 * fun push() {
 *     registry.client().use { client ->
 *         ImageFixture.random().push(client, registry.reference("app:1.0"))
 *     }
 * }
 * ```
 *
 * Configure it before [start]; Java callers use the `with…` methods fluently like any Testcontainers container.
 */
public class RegistryContainer(image: DockerImageName) : GenericContainer<RegistryContainer>(image) {
    /** How clients authenticate to the registry. */
    public enum class Auth {
        /** No authentication. */
        ANONYMOUS,

        /** HTTP Basic, users in an htpasswd file. */
        BASIC,

        /** Bearer tokens issued by a `docker_auth` token service. */
        TOKEN,
    }

    private class User(val name: String, val password: String)

    private val users = ArrayList<User>()
    private val defaultUser = User(DEFAULT_USERNAME, randomPassword())
    private var tokenServiceImage: DockerImageName = RegistryImages.DOCKER_AUTH
    private var legacyKeyId: Boolean? = null
    private var tokenService: TokenService? = null

    /** The authentication mode, [Auth.ANONYMOUS] unless configured. */
    public var auth: Auth = Auth.ANONYMOUS
        private set

    /** A `registry:3` container ([RegistryImages.DISTRIBUTION]). */
    public constructor() : this(RegistryImages.DISTRIBUTION)

    /** A container of the distribution registry [image], e.g. `registry:2.8.3`. */
    public constructor(image: String) : this(DockerImageName.parse(image))

    init {
        withExposedPorts(PORT)
        withEnv("REGISTRY_STORAGE_DELETE_ENABLED", "true")
        withEnv("REGISTRY_HTTP_SECRET", randomPassword())
        withTmpFs(mapOf(STORAGE to "rw"))
        waitingFor(Wait.forHttp("/v2/").forPort(PORT).forStatusCodeMatching { it == 200 || it == 401 })
    }

    /** Sets the authentication mode [auth]. */
    public fun withAuth(auth: Auth): RegistryContainer = apply { this.auth = auth }

    /** Requires HTTP Basic authentication ([Auth.BASIC]). */
    public fun withBasicAuth(): RegistryContainer = withAuth(Auth.BASIC)

    /** Requires Bearer tokens ([Auth.TOKEN]) from a `docker_auth` token service started with the registry. */
    public fun withTokenAuth(): RegistryContainer = withAuth(Auth.TOKEN)

    /**
     * Adds the user [username] (letters, digits and `._@-`) with [password] for [Auth.BASIC] and [Auth.TOKEN]. The
     * first user added replaces the default user and is the one [username], [password], [credentials] and [client] use.
     * Adding a user again changes its password and keeps its position.
     */
    public fun withUser(username: String, password: String): RegistryContainer = apply {
        require(USERNAME.matches(username)) { "invalid user name (letters, digits and ._@- only): $username" }
        require(password.isNotEmpty()) { "the password must not be empty" }
        // replace in place: the first user stays first
        val existing = users.indexOfFirst { it.name == username }
        if (existing >= 0) users[existing] = User(username, password) else users += User(username, password)
    }

    /** The image of the token service for [Auth.TOKEN], default [RegistryImages.DOCKER_AUTH] (1.14 or newer). */
    public fun withTokenServiceImage(image: DockerImageName): RegistryContainer = apply { tokenServiceImage = image }

    /**
     * Whether tokens name their signing key with a libtrust key ID (`registry:2`) instead of the RFC 7638 JWK
     * thumbprint (`registry:3`). By default chosen from the image: legacy for [RegistryImages.DISTRIBUTION_2] and a
     * `registry` image tagged `2…`; set it for another `registry:2` pinned by digest only.
     */
    public fun withLegacyTokenKeyId(legacy: Boolean): RegistryContainer = apply { legacyKeyId = legacy }

    /** The name of the first user ([DEFAULT_USERNAME] unless [withUser] was called). */
    public val username: String get() = (users.firstOrNull() ?: defaultUser).name

    /** The password of the first user (random unless [withUser] was called). */
    public val password: String get() = (users.firstOrNull() ?: defaultUser).password

    /** The credentials of the first user, [Credentials.Anonymous] for [Auth.ANONYMOUS]. */
    public fun credentials(): Credentials = if (auth == Auth.ANONYMOUS) Credentials.Anonymous else Credentials.Basic(username, password)

    /** `host:port` of the registry, e.g. `localhost:32768`; use it as registry of image references. */
    public val endpoint: String get() = "$host:${getMappedPort(PORT)}"

    /** The registry as kirc names it ([endpoint]). */
    public val registry: Registry get() = Registry(endpoint)

    /** The base URI of the registry API, e.g. `http://localhost:32768`. */
    public val baseUri: URI get() = URI("http://$endpoint")

    /** The token realm the registry sends clients to for [Auth.TOKEN], `null` otherwise. */
    public val tokenRealm: URI? get() = tokenService?.let { URI("http://${it.host}:${it.getMappedPort(TOKEN_PORT)}/auth") }

    /** The reference [name] (repository and tag or digest, e.g. `team/app:1.0`) in this registry. */
    public fun reference(name: String): ImageReference = ImageReference.parse("$endpoint/$name")

    /** The repository [name] (e.g. `team/app`) in this registry. */
    public fun repository(name: String): RepositoryRef = RepositoryRef(registry, Repository(name))

    /** Endpoint configuration that reaches this registry over plain HTTP, for [RegistryClient.Builder.registryHosts]. */
    public fun registryHosts(): RegistryHosts = RegistryHosts.builder().endpoint(registry, baseUri).build()

    /** A client builder set up for this registry ([registryHosts]) with the [credentials] of the first user. */
    public fun clientBuilder(): RegistryClient.Builder =
        RegistryClient.builder().registryHosts(registryHosts()).credentials(registry.value, credentials())

    /** A client of this registry with the credentials of the first user; close it after use. */
    public fun client(): RegistryClient = clientBuilder().build()

    /** A client of this registry with [username] and [password] (also wrong ones, to test failures). */
    public fun client(username: String, password: String): RegistryClient =
        RegistryClient.builder().registryHosts(registryHosts()).credentials(registry.value, Credentials.Basic(username, password)).build()

    /** A client of this registry without credentials. */
    public fun anonymousClient(): RegistryClient =
        RegistryClient.builder().registryHosts(registryHosts()).credentials(CredentialProvider.anonymous()).build()

    override fun configure() {
        super.configure()
        val accounts = users.ifEmpty { listOf(defaultUser) }
        when (auth) {
            Auth.ANONYMOUS -> Unit

            Auth.BASIC -> {
                val htpasswd = accounts.joinToString("") { "${it.name}:${Bcrypt.hash(it.password)}\n" }
                withCopyToContainer(Transferable.of(htpasswd), "/auth/htpasswd")
                withEnv("REGISTRY_AUTH", "htpasswd")
                withEnv("REGISTRY_AUTH_HTPASSWD_REALM", "kirc-testing")
                withEnv("REGISTRY_AUTH_HTPASSWD_PATH", "/auth/htpasswd")
            }

            Auth.TOKEN -> {
                val key = TokenKey.generate(ISSUER)
                val service = startTokenService(key, accounts)
                withCopyToContainer(Transferable.of(key.certificatePem), "/certs/token.crt")
                withEnv("REGISTRY_AUTH", "token")
                withEnv("REGISTRY_AUTH_TOKEN_REALM", "http://${service.host}:${service.getMappedPort(TOKEN_PORT)}/auth")
                withEnv("REGISTRY_AUTH_TOKEN_SERVICE", ISSUER)
                withEnv("REGISTRY_AUTH_TOKEN_ISSUER", ISSUER)
                withEnv("REGISTRY_AUTH_TOKEN_ROOTCERTBUNDLE", "/certs/token.crt")
            }
        }
    }

    private fun startTokenService(key: TokenKey, accounts: List<User>): TokenService {
        tokenService?.stop()
        val legacy = legacyKeyId ?: DockerImageName.parse(dockerImageName).let { image ->
            image.asCanonicalNameString() == RegistryImages.DISTRIBUTION_2.asCanonicalNameString() ||
                (image.repository.substringAfterLast('/') == "registry" && ':' !in image.versionPart && image.versionPart.startsWith("2"))
        }
        val config = buildString {
            appendLine("server:")
            appendLine("  addr: \":$TOKEN_PORT\"")
            appendLine("token:")
            appendLine("  issuer: \"$ISSUER\"")
            appendLine("  expiration: 900")
            appendLine("  certificate: \"/certs/token.crt\"")
            appendLine("  key: \"/certs/token.key\"")
            if (!legacy) appendLine("  disable_legacy_key_id: true")
            appendLine("users:")
            accounts.forEach { appendLine("  \"${it.name}\":\n    password: \"${Bcrypt.hash(it.password)}\"") }
            appendLine("acl:")
            accounts.forEach { appendLine("  - match: { account: \"${it.name}\" }\n    actions: [\"*\"]") }
        }
        val container = TokenService(tokenServiceImage)
            .withExposedPorts(TOKEN_PORT)
            .withCommand("/config/auth_config.yml")
            .withCopyToContainer(Transferable.of(config), "/config/auth_config.yml")
            .withCopyToContainer(Transferable.of(key.certificatePem), "/certs/token.crt")
            .withCopyToContainer(Transferable.of(key.privateKeyPem), "/certs/token.key")
            .waitingFor(Wait.forHttp("/auth").forPort(TOKEN_PORT).forStatusCodeMatching { it in 200..499 })
        tokenService = container
        container.start()
        return container
    }

    /** The `docker_auth` container of [Auth.TOKEN]. */
    private class TokenService(image: DockerImageName) : GenericContainer<TokenService>(image)

    override fun start() {
        try {
            super.start()
        } catch (e: RuntimeException) {
            // Testcontainers stops a failed container only once it was created (not after an image pull or create
            // failure), and callers do not stop a container whose start failed: stop the token service of configure()
            stopTokenService()
            throw e
        }
    }

    override fun stop() {
        try {
            super.stop()
        } finally {
            stopTokenService()
        }
    }

    private fun stopTokenService() {
        tokenService?.stop()
        tokenService = null
    }

    public companion object {
        /** The name of the default user of [Auth.BASIC] and [Auth.TOKEN]. */
        public const val DEFAULT_USERNAME: String = "kirc"

        private const val PORT = 5000
        private const val TOKEN_PORT = 5001
        private const val STORAGE = "/var/lib/registry"
        private const val ISSUER = "kirc-testing"
        private val USERNAME = Regex("[A-Za-z0-9._@-]+")

        private fun randomPassword(): String = SecureRandom().let { random ->
            (1..24).map { "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"[random.nextInt(56)] }.joinToString("")
        }
    }
}
