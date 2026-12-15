package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.auth.Scope
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.Headers
import de.cmdjulian.kirc.transport.HttpExecutor
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.RegistryHttp
import java.net.URI

/**
 * [RegistryClient.referrers]: the referrers API with its `Link` pages and `OCI-Filters-Applied`, falling back to the
 * referrers tag (read with [client]) for registries without the API.
 */
internal class ReferrersLister(private val client: RegistryClient, private val http: RegistryHttp) {
    /**
     * See [RegistryClient.referrers]. Follows `Link` pages until a page is empty, at most [MAX_PAGES] pages and
     * [MAX_REFERRERS] referrers, so a registry sending a new `Link` on every page cannot make this loop forever.
     */
    fun list(repository: RepositoryRef, subject: Digest, artifactType: String?): List<Descriptor> {
        val result = ArrayList<Descriptor>()
        val seen = HashSet<URI>()
        val path = "/v2/${repository.path}/referrers/$subject" + Protocol.query(mapOf("artifactType" to artifactType))
        var uri: URI? = http.uri(repository.registry, path)
        while (uri != null && seen.add(uri)) {
            val request = HttpRequest("GET", uri, Headers.of("Accept", MediaTypes.OCI_INDEX))
            val response = http.execute(repository.registry, setOf(Scope.pull(repository.path)), request)
            if (response.status == 404 && seen.size == 1) {
                HttpExecutor.discard(response)
                return fromTag(repository, subject, artifactType)
            }
            if (response.status !in 200..299) throw http.http.errorOf(request, response)
            val page = response.use { readPage(request, it, artifactType) }
            result += page.referrers
            if (result.size > MAX_REFERRERS || (page.next != null && seen.size >= MAX_PAGES)) {
                throw InvalidManifestException(
                    "$request: too many referrers pages or referrers (at most $MAX_PAGES pages and $MAX_REFERRERS referrers)",
                )
            }
            uri = page.next.takeIf { !page.empty }
        }
        return result
    }

    /**
     * The [referrers] of one response and the [next] page, `null` if it is the last one; [empty] if the response
     * listed no referrers at all (before filtering).
     */
    private class ReferrersPage(val referrers: List<Descriptor>, val next: URI?, val empty: Boolean)

    private fun readPage(request: HttpRequest, response: HttpResponse, artifactType: String?): ReferrersPage {
        val bytes = Protocol.readLimited(response, ManifestResponse.MAX_SIZE) { size ->
            InvalidManifestException("$request: referrers index too large: $size bytes, at most ${ManifestResponse.MAX_SIZE} are allowed")
        }
        val manifests = ImageIndex.parse(bytes).manifests
        val filtered =
            response.headers.values("OCI-Filters-Applied").flatMap { it.split(',') }.any { it.trim() == "artifactType" }
        val referrers = if (artifactType != null && !filtered) manifests.filter { it.artifactType == artifactType } else manifests
        val next = Protocol.nextLink(response.headers.values("Link"))?.let { Protocol.resolve(request.uri, it) }
        return ReferrersPage(referrers, next, manifests.isEmpty())
    }

    /** The referrers in the referrers tag of [subject], for registries without the referrers API. */
    private fun fromTag(repository: RepositoryRef, subject: Digest, artifactType: String?): List<Descriptor> {
        val manifest = try {
            client.manifest(repository.withTag(Protocol.referrersTag(subject)))
        } catch (_: NotFoundException) {
            return emptyList()
        }
        val manifests = ImageIndex.parse(manifest.rawBytes).manifests
        return if (artifactType == null) manifests else manifests.filter { it.artifactType == artifactType }
    }

    private companion object {
        /** The most pages [list] follows. */
        const val MAX_PAGES = 10_000

        /** The most referrers [list] collects. */
        const val MAX_REFERRERS = 100_000
    }
}
