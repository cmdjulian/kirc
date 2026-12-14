package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.RegistryHosts
import java.net.URI
import java.net.URISyntaxException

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

    /**
     * See [endpoint]; [baseUri] is parsed as a [URI].
     *
     * @throws IllegalArgumentException if [baseUri] is no valid URI; the message does not repeat it, it may hold a password
     */
    public fun endpoint(registry: String, baseUri: String) {
        @Suppress("SwallowedException") // its message, and so a cause, echoes the whole input, user info included
        val uri = try {
            URI(baseUri)
        } catch (e: URISyntaxException) {
            throw IllegalArgumentException("invalid base URI for $registry: ${e.reason} at index ${e.index}")
        }
        builder.endpoint(registry, uri)
    }

    internal fun build(): RegistryHosts = builder.build()
}
