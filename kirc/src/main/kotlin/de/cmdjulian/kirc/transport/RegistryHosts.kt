package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.model.Registry
import java.net.URI

/**
 * Maps a [Registry] to the base URIs its API is served at, like the Docker daemon:
 *
 * - Docker Hub (`docker.io`) is served at `https://registry-1.docker.io`
 * - every registry is reached over `https`; insecure registries (`localhost`, `127.0.0.0/8`, `::1` and those
 *   configured with [Builder.insecure]) fall back to plain `http` if `https` fails
 * - like Docker, `https` connections to insecure registries need not present a valid certificate: pass the same
 *   instance to [JdkHttpTransport.Builder.insecureRegistries] for that
 * - [Builder.endpoint] replaces the endpoints of a registry, e.g. to reach it through another host name
 *
 * Immutable and thread-safe.
 */
public class RegistryHosts private constructor(builder: Builder) {
    private val insecure: Set<String> = builder.insecure.toSet()
    private val endpoints: Map<Registry, List<URI>> = builder.endpoints.mapValues { it.value.toList() }

    /**
     * The base URIs of [registry] in the order to try them: the configured endpoints if any, otherwise `https`
     * and, for insecure registries, `http`.
     *
     * @throws InvalidReferenceException if the name of [registry] is valid but cannot be addressed as a host, e.g.
     *   `foo.123:5000` (numeric last label), `300.1.1.1` (not an IPv4 address) or `host:99999999999` (port too large)
     */
    public fun endpoints(registry: Registry): List<URI> = endpoints[registry] ?: buildList {
        add(base("https", registry))
        if (isInsecure(registry)) add(base("http", registry))
    }

    private fun base(scheme: String, registry: Registry): URI {
        val uri = URI("$scheme://${registry.apiHost}")
        if (uri.host == null) {
            throw InvalidReferenceException(registry.value, "the registry host cannot be addressed as $scheme://${registry.apiHost}")
        }
        return uri
    }

    /**
     * Whether [registry] may be reached over plain `http` and without certificate verification: loopback hosts
     * (`localhost`, `127.0.0.0/8`, `::1`) and registries configured with [Builder.insecure].
     */
    public fun isInsecure(registry: Registry): Boolean {
        if (registry.isDockerHub) return false
        val host = registry.host.lowercase()
        return registry.value.lowercase() in insecure || isLoopback(host)
    }

    /** Whether the server at [host] and [port] (as a TLS peer, e.g. `::1` without brackets) is insecure. */
    internal fun isInsecure(host: String?, port: Int): Boolean {
        if (host.isNullOrEmpty()) return false
        val name = host.lowercase().let { if (':' in it && !it.startsWith("[")) "[$it]" else it }
        return isLoopback(name) || "$name:$port" in insecure || (port == 443 && name in insecure)
    }

    private fun isLoopback(host: String) = host == "localhost" || host == "[::1]" || isLoopbackIpv4(host)

    private fun isLoopbackIpv4(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts[0] == "127" && parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
    }

    /** Configures [RegistryHosts]. Not thread-safe. */
    public class Builder internal constructor() {
        internal val insecure = LinkedHashSet<String>()
        internal val endpoints = LinkedHashMap<Registry, MutableList<URI>>()

        /**
         * Marks [registry] (e.g. `myregistry:5000`, matched exactly) insecure like Docker's `insecure-registries`:
         * plain `http` is tried after `https` failed, and with [JdkHttpTransport.Builder.insecureRegistries] its
         * certificate is not verified.
         */
        public fun insecure(registry: String): Builder = insecure(Registry(registry))

        /** See [insecure]. */
        public fun insecure(registry: Registry): Builder = apply { insecure += registry.value.lowercase() }

        /**
         * Serves [registry] from [baseUri] (`http(s)://host[:port]`, no path) instead of its own host. Call it several
         * times to add fallbacks tried in order.
         */
        public fun endpoint(registry: String, baseUri: URI): Builder = endpoint(Registry(registry), baseUri)

        /** See [endpoint]. */
        public fun endpoint(registry: Registry, baseUri: URI): Builder = apply {
            endpoints.getOrPut(registry) { ArrayList() } += checkBase(baseUri)
        }

        /** Creates the [RegistryHosts]. */
        public fun build(): RegistryHosts = RegistryHosts(this)

        private fun checkBase(uri: URI): URI {
            require(
                uri.isAbsolute && uri.scheme.lowercase() in setOf("http", "https") && uri.host != null &&
                    (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") && uri.rawQuery == null && uri.rawUserInfo == null,
            ) { "not a registry base URI (http(s)://host[:port]): ${uri.redacted()}" }
            return URI("${uri.scheme.lowercase()}://${uri.rawAuthority}")
        }
    }

    public companion object {
        /** The defaults: no endpoint overrides, only loopback registries are insecure. */
        @JvmField
        public val DEFAULT: RegistryHosts = Builder().build()

        /** Returns a new builder. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}
