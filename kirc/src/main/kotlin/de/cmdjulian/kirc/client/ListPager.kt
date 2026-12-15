package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.auth.Scope
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.RegistryHttp
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI

/** The paginated lists of the distribution API (catalog and tags): JSON objects with a string array field, `Link` pages. */
internal class ListPager(private val http: RegistryHttp) {
    private class RawPage(val items: List<String>, val next: URI?, val status: Int)

    /** One page: the items of [field] of [pathAndQuery] and the `last` to continue with. */
    fun page(registry: Registry, scopes: Set<Scope>, pathAndQuery: String, field: String): Page {
        val page = fetchPage(registry, scopes, http.uri(registry, pathAndQuery), field)
        val last = page.next?.let { Protocol.queryParameter(it, "last") ?: page.items.lastOrNull() }
        return Page(page.items, last)
    }

    /**
     * All items of [field] of [path], following the `Link` headers of the pages: at most [MAX_PAGES] pages and
     * [MAX_ITEMS] items, so a registry sending a new `Link` on every page cannot make this loop forever.
     */
    fun all(registry: Registry, scopes: Set<Scope>, path: String, field: String): List<String> {
        val result = ArrayList<String>()
        val seen = HashSet<URI>()
        var uri: URI? = http.uri(registry, path)
        while (uri != null && seen.add(uri)) {
            val page = fetchPage(registry, scopes, uri, field)
            result += page.items
            if (result.size > MAX_ITEMS || (page.next != null && seen.size >= MAX_PAGES)) {
                throw UnexpectedStatusException(
                    "GET $uri: invalid response, too many pages or items (at most $MAX_PAGES pages and $MAX_ITEMS items)",
                    page.status,
                )
            }
            uri = page.next.takeIf { page.items.isNotEmpty() }
        }
        return result
    }

    private fun fetchPage(registry: Registry, scopes: Set<Scope>, uri: URI, field: String): RawPage {
        val request = HttpRequest("GET", uri, Headers.of("Accept", "application/json"))
        http.send(registry, scopes, request).use { response ->
            val bytes = Protocol.readLimited(response, MAX_LIST_SIZE) { size ->
                UnexpectedStatusException("$request: invalid response, list too large: $size bytes", response.status)
            }
            val json = try {
                Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: throw UnexpectedStatusException("$request: invalid response, not a JSON object", response.status)
            val items = (json[field] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            val next = Protocol.nextLink(response.headers.values("Link"))?.let { Protocol.resolve(uri, it) }
            return RawPage(items, next, response.status)
        }
    }

    private companion object {
        const val MAX_LIST_SIZE = 16 * 1024 * 1024

        /** The most pages [all] follows. */
        const val MAX_PAGES = 10_000

        /** The most items [all] collects. */
        const val MAX_ITEMS = 1_000_000
    }
}
