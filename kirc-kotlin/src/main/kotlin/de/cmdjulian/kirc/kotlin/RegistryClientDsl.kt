package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.transport.HttpTransport
import de.cmdjulian.kirc.transport.RegistryHosts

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
 *     blobCache = myCache
 * }
 * ```
 *
 * The DSL only drives [RegistryClient.Builder]: what [block] leaves out keeps the builder's default, and the builder
 * checks the values ([IllegalArgumentException] for invalid ones). Close the client when done.
 */
public operator fun RegistryClient.Companion.invoke(block: RegistryClientDsl.() -> Unit): RegistryClient =
    RegistryClientDsl().apply(block).toBuilder().build()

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
     * The cache every blob read goes through, see [RegistryClient.Builder.blobCache] and [BlobCache]; `null` (default)
     * reads without one.
     */
    public var blobCache: BlobCache? = null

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
        blobCache?.let(builder::blobCache)
        timeouts.applyTo(builder)
        transfers.applyTo(builder)
        return builder
    }
}
