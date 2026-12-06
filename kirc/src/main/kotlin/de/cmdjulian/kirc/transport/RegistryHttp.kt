package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RequestTimeoutException
import de.cmdjulian.kirc.auth.Authorizer
import de.cmdjulian.kirc.auth.Scope
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.HttpExecutor.Origin
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Sends authenticated requests to registries: picks the endpoint of a registry from [hosts] once (the first one whose
 * `/v2/` answers, so insecure registries fall back from `https` to `http`) and runs requests through [http] with
 * [authorizer]. The low-level client builds on it.
 */
internal class RegistryHttp(val http: HttpExecutor, val authorizer: Authorizer, val hosts: RegistryHosts = RegistryHosts.DEFAULT) {
    private val endpoints = ConcurrentHashMap<Registry, URI>()

    /**
     * The base URI [registry] is reached at, e.g. `https://registry-1.docker.io`.
     *
     * @throws NetworkException if no endpoint can be reached
     */
    fun endpoint(registry: Registry): URI {
        endpoints[registry]?.let { return it }
        var failure: KircException? = null
        for (candidate in hosts.endpoints(registry)) {
            failure = try {
                authorizer.challenges(candidate)
                return endpoints.putIfAbsent(registry, candidate) ?: candidate
            } catch (e: NetworkException) {
                failure?.apply { addSuppressed(e) } ?: e
            } catch (e: RequestTimeoutException) {
                failure?.apply { addSuppressed(e) } ?: e
            }
        }
        throw failure ?: NetworkException("no endpoint for $registry")
    }

    /**
     * Builds the URI of [pathAndQuery] (e.g. `/v2/library/ubuntu/manifests/latest`) on the endpoint of [registry].
     */
    fun uri(registry: Registry, pathAndQuery: String): URI {
        require(pathAndQuery.startsWith("/")) { "path must start with /: $pathAndQuery" }
        return URI(endpoint(registry).toString() + pathAndQuery)
    }

    /**
     * Executes [request] authenticated for [registry] with [scopes]; see [HttpExecutor.execute]. Only requests to the
     * endpoint of [registry] are authenticated: a request to another origin (e.g. an upload `Location` or a `Link` the
     * registry pointed to) is sent without credentials, like Docker and containerd do.
     */
    fun execute(registry: Registry, scopes: Set<Scope>, request: HttpRequest, retryPostSend: Boolean = true): HttpResponse =
        http.execute(request, authContext(registry, scopes, request), retryPostSend)

    /** Like [execute], but throws the matching registry exception for a response that is not 2xx. */
    fun send(registry: Registry, scopes: Set<Scope>, request: HttpRequest): HttpResponse =
        http.send(request, authContext(registry, scopes, request))

    private fun authContext(registry: Registry, scopes: Set<Scope>, request: HttpRequest): AuthContext? =
        if (Origin.of(request.uri) == Origin.of(endpoint(registry))) AuthContext(authorizer, registry, scopes) else null
}
