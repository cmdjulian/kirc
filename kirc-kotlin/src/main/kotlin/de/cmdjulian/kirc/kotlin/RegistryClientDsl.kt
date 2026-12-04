package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.HttpTransport
import de.cmdjulian.kirc.transport.RegistryHosts
import java.net.URI
import java.nio.file.Path
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Marks the kirc configuration DSL: a nested block does not see the functions of the blocks around it. */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
public annotation class KircDsl

/**
 * Creates a [RegistryClient] configured by [block]:
 *
 * ```kotlin
 * val client = RegistryClient {
 *     credentials {
 *         dockerConfig()
 *         registry("ghcr.io") { basic("bot", token) }
 *     }
 *     hosts { insecure("localhost:5000") }
 *     transfers { maxParallel = 8 }
 *     timeouts { connect = 10.seconds; idle = 1.minutes }
 * }
 * ```
 *
 * The DSL only drives [RegistryClient.Builder]: what [block] leaves out keeps the builder's default, and the builder
 * checks the values ([IllegalArgumentException] for invalid ones). Close the client when done.
 */
@OptIn(ExperimentalContracts::class)
public operator fun RegistryClient.Companion.invoke(block: RegistryClientDsl.() -> Unit): RegistryClient {
    contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
    return RegistryClientDsl().apply(block).toBuilder().build()
}

/**
 * The configuration of a [RegistryClient], see [RegistryClient.Companion.invoke]. Every setting maps to a method of
 * [RegistryClient.Builder]; `null` and settings not made keep the builder's default.
 */
@KircDsl
public class RegistryClientDsl internal constructor() {
    private var transport: HttpTransport? = null
    private val credentials = CredentialsDsl()
    private var hostsDsl: HostsDsl? = null
    private var registryHosts: RegistryHosts? = null
    private val timeouts = TimeoutsDsl()
    private val transfers = TransfersDsl()

    /** The `User-Agent` header, see [RegistryClient.Builder.userAgent]; `null` keeps `kirc/<version>`. */
    public var userAgent: String? = null

    /**
     * Attempts per HTTP exchange including the first one, 1 disables retries; see [RegistryClient.Builder.maxAttempts].
     * `null` keeps the default (3).
     */
    public var maxAttempts: Int? = null

    /**
     * The transport to use instead of the default JDK one, see [RegistryClient.Builder.transport]; the client does not
     * close it, and the connect timeout and TLS settings of insecure registries are up to it.
     */
    public fun transport(transport: HttpTransport) {
        this.transport = transport
    }

    /** Where credentials come from (anonymous if never called); calling it again adds to the earlier blocks. */
    public fun credentials(block: CredentialsDsl.() -> Unit) {
        credentials.block()
    }

    /**
     * Endpoints and insecure registries, see [RegistryHosts]; calling it again adds to the earlier blocks. Excludes
     * the overload taking [RegistryHosts].
     */
    public fun hosts(block: HostsDsl.() -> Unit) {
        (hostsDsl ?: HostsDsl().also { hostsDsl = it }).block()
    }

    /** Uses [hosts] as built, see [RegistryClient.Builder.registryHosts]. Excludes the overload taking a block. */
    public fun hosts(hosts: RegistryHosts) {
        registryHosts = hosts
    }

    /** The timeouts of HTTP exchanges. */
    public fun timeouts(block: TimeoutsDsl.() -> Unit) {
        timeouts.block()
    }

    /** The blob transfers of the high-level operations. */
    public fun transfers(block: TransfersDsl.() -> Unit) {
        transfers.block()
    }

    /** The core builder with every setting made here applied. */
    internal fun toBuilder(): RegistryClient.Builder {
        val builder = RegistryClient.builder()
        transport?.let(builder::transport)
        credentials.applyTo(builder)
        require(registryHosts == null || hostsDsl == null) { "hosts(RegistryHosts) and hosts { } exclude each other" }
        (registryHosts ?: hostsDsl?.build())?.let(builder::registryHosts)
        userAgent?.let(builder::userAgent)
        maxAttempts?.let(builder::maxAttempts)
        timeouts.applyTo(builder)
        transfers.applyTo(builder)
        return builder
    }
}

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

            sources.isEmpty() && registries.size == 1 -> registries.entries.single().let { [registry, credentials] ->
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

/** Endpoints and insecure registries, see [RegistryHosts.Builder]; by default only loopback registries are insecure. */
@KircDsl
public class HostsDsl internal constructor() {
    private val builder = RegistryHosts.builder()

    /** Marks [registry] (e.g. `myregistry:5000`) insecure like Docker's `insecure-registries`, see [RegistryHosts.Builder.insecure]. */
    public fun insecure(registry: String) {
        builder.insecure(registry)
    }

    /** See [insecure]. */
    public fun insecure(registry: Registry) {
        builder.insecure(registry)
    }

    /**
     * Serves [registry] from [baseUri] (`http(s)://host[:port]`) instead of its own host, see
     * [RegistryHosts.Builder.endpoint]; call it again to add fallbacks tried in order.
     */
    public fun endpoint(registry: String, baseUri: URI) {
        builder.endpoint(registry, baseUri)
    }

    /** See [endpoint]. */
    public fun endpoint(registry: Registry, baseUri: URI) {
        builder.endpoint(registry, baseUri)
    }

    /** See [endpoint]; [baseUri] is parsed as a [URI]. */
    public fun endpoint(registry: String, baseUri: String) {
        builder.endpoint(registry, URI(baseUri))
    }

    internal fun build(): RegistryHosts = builder.build()
}

/**
 * The timeouts of HTTP exchanges. `null` keeps the default, [Duration.INFINITE] disables a timeout (waits forever).
 */
@KircDsl
public class TimeoutsDsl internal constructor() {
    /** The connect timeout of the default transport (default 30 s), see [RegistryClient.Builder.connectTimeout]. */
    public var connect: Duration? = null

    /**
     * How long a response body read may block before the connection is closed (default 60 s), see
     * [RegistryClient.Builder.idleTimeout].
     */
    public var idle: Duration? = null

    /**
     * How long to wait for response headers after the request body made progress (default 5 min), see
     * [RegistryClient.Builder.responseTimeout].
     */
    public var response: Duration? = null

    internal fun applyTo(builder: RegistryClient.Builder) {
        connect?.let { builder.connectTimeout(it.toJava()) }
        idle?.let { builder.idleTimeout(it.toJava()) }
        response?.let { builder.responseTimeout(it.toJava()) }
    }

    private fun Duration.toJava(): java.time.Duration? = if (this == Duration.INFINITE) null else toJavaDuration()
}

/** The blob transfers of the high-level operations. `null` keeps the default. */
@KircDsl
public class TransfersDsl internal constructor() {
    /**
     * The maximum number of parallel blob transfers (default 5), also the size of the default transport's client pool;
     * see [RegistryClient.Builder.maxParallelTransfers]. A client-wide cap: the `parallelism` of an operation
     * ([de.cmdjulian.kirc.image.TransferOption.parallelism]) chooses how many of these one transfer uses.
     */
    public var maxParallel: Int? = null

    /**
     * Uploads blobs of known size in chunks of this many bytes instead of one streamed request; `null` (default)
     * streams. See [RegistryClient.Builder.chunkSize].
     */
    public var chunkSize: Long? = null

    internal fun applyTo(builder: RegistryClient.Builder) {
        maxParallel?.let(builder::maxParallelTransfers)
        chunkSize?.let(builder::chunkSize)
    }
}
