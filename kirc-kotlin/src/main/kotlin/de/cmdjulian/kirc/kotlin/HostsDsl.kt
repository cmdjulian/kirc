package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.RegistryHosts
import java.net.URI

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
