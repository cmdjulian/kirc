package de.cmdjulian.kirc.cli.supplychain.osv

import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import de.cmdjulian.kirc.cli.supplychain.sbom.normalizePythonName
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Raised when OSV cannot be reached or answers with an error. */
internal open class OsvException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Raised when OSV has no vulnerability with the requested id. */
internal class OsvNotFoundException(val id: String) : OsvException("OSV has no vulnerability with the id '$id'")

/**
 * A client of the OSV API (https://google.github.io/osv.dev/api/) on the JDK's [HttpClient].
 *
 * Requests that OSV rate limits or fails transiently (HTTP 429, 502, 503, 504, a dropped connection) are retried up to [maxAttempts] times in
 * all, after the `Retry-After` delay (at most 30 seconds) or an exponential backoff from one second; [sleep] waits
 * (injectable for tests). Other failures raise an [OsvException] that names the request. [baseUrl] is injectable for
 * tests. Vulnerability records are cached for the client's lifetime. Closing the client closes the [HttpClient] only when
 * it created it. Thread-safe.
 */
internal class OsvClient(
    private val baseUrl: URI = DEFAULT_BASE_URL,
    httpClient: HttpClient? = null,
    private val maxAttempts: Int = 4,
    private val requestTimeout: Duration = Duration.ofSeconds(60),
    private val sleep: (Long) -> Unit = Thread::sleep,
) : AutoCloseable {
    private val ownsClient = httpClient == null
    private val vulnCache = ConcurrentHashMap<String, OsvVulnerability>()
    private val unknownIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val http: HttpClient = httpClient ?: HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
    }

    /**
     * Looks up the known vulnerabilities of [packages] with `POST /v1/querybatch` (1000 queries per request, following
     * `next_page_token`), one query per distinct OSV package and version (binary packages of one source package share
     * it). Packages OSV cannot be asked about are returned as skipped with the reason, see [osvMapping]. The records of
     * Red Hat packages are read to keep those of the image's release only.
     */
    fun queryPackages(packages: List<SbomPackage>, os: OsRelease? = null): PackageVulnerabilityReport {
        val (mapped, skipped) = mapPackages(packages, os)
        val ids = queryVulnerabilityIds(mapped.keys.toList())
        // "Red Hat" answers for every release: the records' affected entries say which concern this one
        val releaseBound = ids.filterKeys { it.affectedEcosystemPrefix != null }.values.flatten().distinct()
        val details = if (releaseBound.isEmpty()) emptyMap() else fetchDetails(this, releaseBound, DETAIL_CONCURRENCY, ArrayList())
        val vulnerable = mapped.flatMap { (key, owners) ->
            val found = ids[key].orEmpty().filter { id -> details[id]?.let(key::isRelevant) ?: true }.sorted()
            if (found.isEmpty()) emptyList() else owners.map { PackageVulnerabilities(it, key.pkg, key.version, found) }
        }.sortedWith(compareBy({ it.pkg.name }, { it.pkg.version }))
        return PackageVulnerabilityReport(vulnerable, mapped.values.sumOf { it.size }, skipped)
    }

    /**
     * The vulnerability ids of each of [keys] from `POST /v1/querybatch`: [BATCH_SIZE] queries per request, the queries
     * with a `next_page_token` asked again with it until OSV has no more pages.
     */
    fun queryVulnerabilityIds(keys: List<OsvMapping.Mapped>): Map<OsvMapping.Mapped, Set<String>> {
        val ids = LinkedHashMap<OsvMapping.Mapped, LinkedHashSet<String>>()
        for (chunk in keys.distinct().chunked(BATCH_SIZE)) {
            var pending: List<Pair<OsvMapping.Mapped, String?>> = chunk.map { it to null }
            var rounds = 0
            while (pending.isNotEmpty()) {
                if (++rounds > MAX_PAGES) throw OsvException("OSV kept paginating the batch query after $MAX_PAGES pages")
                val request = OsvBatchRequest(pending.map { (key, token) -> OsvQuery(key.pkg, key.version, token) })
                val response = post("/v1/querybatch", OsvBatchRequest.serializer(), request, OsvBatchResponse.serializer())
                if (response.results.size != pending.size) {
                    throw OsvException("OSV answered ${response.results.size} results to ${pending.size} batch queries")
                }
                val next = ArrayList<Pair<OsvMapping.Mapped, String?>>()
                for ((i, result) in response.results.withIndex()) {
                    val key = pending[i].first
                    ids.getOrPut(key) { LinkedHashSet() } += result.vulns.map { it.id }
                    result.nextPageToken?.takeIf { it.isNotEmpty() }?.let { next += key to it }
                }
                pending = next
            }
        }
        return ids
    }

    /**
     * Checks whether [packages] are affected by the vulnerability [id] (a CVE, GHSA or any OSV id).
     *
     * Reads `GET /v1/vulns/<id>` and, as a CVE record often names no packages itself, the records derived from it for the
     * distributions in the SBOM (`ALPINE-`, `DEBIAN-`, `UBUNTU-` + the CVE id) and its aliases and related records of
     * the SBOM's ecosystems (at most [maxRecords] in all). The SBOM packages those records list as affected (same
     * ecosystem family and name) are the candidates; each is asked about with `POST /v1/query` at its version and is
     * affected when a returned vulnerability is the id, one of its aliases or one of the records read, or names one of
     * them as alias or upstream. Fixed versions come from the matching records. When no record names a package of the
     * SBOM, all its packages are looked up and the vulnerabilities naming the id as alias or upstream decide (at most
     * [maxFallbackRecords] records read). Fails with an [OsvNotFoundException] for an id OSV does not know.
     */
    fun checkCve(
        id: String,
        packages: List<SbomPackage>,
        os: OsRelease? = null,
        maxRecords: Int = 20,
        maxFallbackRecords: Int = 500,
    ): CveCheckReport {
        val wanted = id.trim()
        require(wanted.isNotEmpty()) { "vulnerability id must not be empty" }
        val record = getVulnerability(wanted)
        val (mapped, skipped) = mapPackages(packages, os)
        val families = mapped.keys.map { ecosystemFamily(it.pkg.ecosystem) }.toSet()
        val records = linkedMapOf(record.id.uppercase() to record)
        val extraIds = LinkedHashSet<String>()
        for (family in families) extraIds += derivedIds(wanted, family) + derivedIds(record.id, family)
        val prefixes = families.flatMap(::relatedIdPrefixes).distinct()
        extraIds += (record.aliases + record.related).filter { related -> prefixes.any { related.startsWith(it, ignoreCase = true) } }
        for (extra in extraIds) {
            if (records.size >= maxRecords) break
            if (extra.uppercase() in records) continue
            try {
                getVulnerability(extra).let { records[it.id.uppercase()] = it }
            } catch (_: OsvNotFoundException) {
                // a derived id that OSV does not have, e.g. no Alpine record for the CVE
            }
        }
        val interest = HashSet<String>()
        interest += wanted.uppercase()
        for (r in records.values) {
            interest += r.id.uppercase()
            interest += (r.aliases + r.upstream).map { it.uppercase() }
        }
        val affectedPackages = records.values.flatMap { r -> r.affected.mapNotNull { it.pkg } }
            .map { OsvPackage(it.name, it.ecosystem) }.distinct()

        val candidates = ArrayList<CveCandidate>()
        for ((key, owners) in mapped) {
            if (affectedPackages.none { sameOsvPackage(it, key.pkg) }) continue
            val matched = queryAll(key).filter { matchesAny(it, interest) && key.isRelevant(it) }
            val fixed = matched.ifEmpty { records.values.toList() }.flatMap(key::fixedVersions).distinct()
            for (owner in owners) {
                candidates += CveCandidate(owner, key.pkg, key.version, matched.isNotEmpty(), matched.map { it.id }.sorted(), fixed)
            }
        }
        val notes = ArrayList<String>()
        val searched = if (candidates.isEmpty() && mapped.isNotEmpty()) {
            candidates += searchAllPackages(mapped, interest, maxFallbackRecords, notes)
            true
        } else {
            false
        }
        val affectedNames = affectedPackages.map { it.name.lowercase() }.toSet()
        val unchecked = skipped.filter { s -> s.pkg.name.lowercase() in affectedNames || s.pkg.sourceName?.lowercase() in affectedNames }
        return CveCheckReport(
            id = record.id,
            summary = record.summary,
            aliases = (record.aliases + record.upstream).distinct(),
            affectedPackages = affectedPackages,
            candidates = candidates,
            notPresent = candidates.isEmpty(),
            message = cveVerdict(record.id, affectedPackages, candidates, if (searched) mapped.values.sumOf { it.size } else null),
            unchecked = unchecked,
            notes = notes,
        )
    }

    /**
     * The fallback of [checkCve] when no record names a package of the SBOM (Red Hat, AlmaLinux and Rocky advisories
     * link to a CVE only by their `upstream` ids): every package's vulnerabilities from `querybatch`, then the details
     * of those that may be the CVE (ids naming another CVE are skipped, at most [maxRecords] fetched).
     */
    private fun searchAllPackages(
        mapped: Map<OsvMapping.Mapped, List<SbomPackage>>,
        interest: Set<String>,
        maxRecords: Int,
        notes: MutableList<String>,
    ): List<CveCandidate> {
        val ids = queryVulnerabilityIds(mapped.keys.toList())
        val otherCve = Regex("CVE-\\d+-\\d+")
        val maybe = ids.values.flatten().distinct().filter { id ->
            id.uppercase() in interest || otherCve.find(id.uppercase())?.value.let { it == null || it in interest }
        }
        if (maybe.size > maxRecords) notes += "${maybe.size} vulnerability records could match, only $maxRecords were read"
        val details = fetchDetails(this, maybe.take(maxRecords), DETAIL_CONCURRENCY, notes)
        return mapped.flatMap { (key, owners) ->
            val matched = ids[key].orEmpty().mapNotNull { details[it] }.filter { matchesAny(it, interest) && key.isRelevant(it) }
            if (matched.isEmpty()) return@flatMap emptyList()
            val fixed = matched.flatMap(key::fixedVersions).distinct()
            owners.map { CveCandidate(it, key.pkg, key.version, true, matched.map { v -> v.id }.sorted(), fixed) }
        }
    }

    private fun matchesAny(vuln: OsvVulnerability, ids: Set<String>): Boolean =
        vuln.id.uppercase() in ids || (vuln.aliases + vuln.upstream).any { it.uppercase() in ids }

    /** `GET /v1/vulns/<id>`, cached per client (records are fetched once however many packages or scans name them). */
    fun getVulnerability(id: String): OsvVulnerability {
        val key = id.uppercase()
        vulnCache[key]?.let { return it }
        // an id OSV does not know (an alias it has no record of) is not asked for again
        if (key in unknownIds) throw OsvNotFoundException(id)
        return try {
            fetchVulnerability(id).also { vulnCache[key] = it }
        } catch (e: OsvNotFoundException) {
            unknownIds += key
            throw e
        }
    }

    private fun fetchVulnerability(id: String): OsvVulnerability {
        val path = "/v1/vulns/" + URLEncoder.encode(id, Charsets.UTF_8).replace("+", "%20")
        val request = HttpRequest.newBuilder(resolve(path)).timeout(requestTimeout).header("Accept", "application/json").GET().build()
        return decode(send(request, path) { OsvNotFoundException(id) }, OsvVulnerability.serializer(), path)
    }

    /** `POST /v1/query` for [key], all pages. */
    private fun queryAll(key: OsvMapping.Mapped): List<OsvVulnerability> {
        val vulns = ArrayList<OsvVulnerability>()
        var token: String? = null
        var pages = 0
        do {
            if (++pages > MAX_PAGES) throw OsvException("OSV kept paginating the query for ${key.pkg.name} after $MAX_PAGES pages")
            val response = post("/v1/query", OsvQuery.serializer(), OsvQuery(key.pkg, key.version, token), OsvQueryResponse.serializer())
            vulns += response.vulns
            token = response.nextPageToken?.takeIf { it.isNotEmpty() }
        } while (token != null)
        return vulns
    }

    private fun <I, O> post(path: String, inSerializer: KSerializer<I>, body: I, outSerializer: KSerializer<O>): O {
        val request = HttpRequest.newBuilder(resolve(path))
            .timeout(requestTimeout)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(osvJson.encodeToString(inSerializer, body)))
            .build()
        return decode(send(request, path) { OsvException("OSV returned HTTP 404 for $path") }, outSerializer, path)
    }

    private fun <O> decode(body: ByteArray, serializer: KSerializer<O>, path: String): O = try {
        osvJson.decodeFromString(serializer, String(body, Charsets.UTF_8))
    } catch (e: SerializationException) {
        throw OsvException("OSV returned an unreadable answer for $path: ${e.message}", e)
    } catch (e: IllegalArgumentException) {
        throw OsvException("OSV returned an unreadable answer for $path: ${e.message}", e)
    }

    private fun send(request: HttpRequest, path: String, notFound: () -> OsvException): ByteArray {
        var attempt = 0
        while (true) {
            attempt++
            val response = try {
                http.send(request, HttpResponse.BodyHandlers.ofByteArray())
            } catch (e: HttpTimeoutException) {
                // a timeout already waited long enough
                throw OsvException("OSV request ${request.method()} $path failed: ${e.message ?: e.toString()}", e)
            } catch (e: ConnectException) {
                // a refused connection finds no server
                throw OsvException("OSV request ${request.method()} $path failed: ${e.message ?: e.toString()}", e)
            } catch (e: IOException) {
                // a dropped connection (reset, EOF) is worth another try
                if (attempt < maxAttempts) {
                    sleep(INITIAL_BACKOFF_MS shl (attempt - 1))
                    continue
                }
                throw OsvException("OSV request ${request.method()} $path failed: ${e.message ?: e.toString()}", e)
            }
            val status = response.statusCode()
            when {
                status in 200..299 -> return response.body()

                status == 404 -> throw notFound()

                status in RETRYABLE && attempt < maxAttempts -> sleep(retryDelay(response, attempt))

                status == 429 -> throw OsvException("OSV rate limited ${request.method()} $path (HTTP 429) $attempt times; try again later")

                else -> {
                    val excerpt = String(response.body(), Charsets.UTF_8).take(300).trim()
                    throw OsvException(
                        "OSV returned HTTP $status for ${request.method()} $path" + if (excerpt.isEmpty()) "" else ": $excerpt",
                    )
                }
            }
        }
    }

    private fun retryDelay(response: HttpResponse<*>, attempt: Int): Long {
        val retryAfter = response.headers().firstValue("Retry-After").orElse(null)?.trim()?.toLongOrNull()
        return if (retryAfter != null) (retryAfter * 1000).coerceIn(0, MAX_RETRY_AFTER_MS) else INITIAL_BACKOFF_MS shl (attempt - 1)
    }

    private fun resolve(path: String): URI = URI.create(baseUrl.toString().trimEnd('/') + path)

    override fun close() {
        if (ownsClient) http.close()
    }

    companion object {
        /** The public OSV API. */
        val DEFAULT_BASE_URL: URI = URI.create("https://api.osv.dev")

        /** The most queries OSV accepts in one batch request. */
        const val BATCH_SIZE = 1000
        private const val MAX_PAGES = 50
        private const val DETAIL_CONCURRENCY = 8
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_RETRY_AFTER_MS = 30_000L
        private val RETRYABLE = setOf(429, 502, 503, 504)
        private val osvJson = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            encodeDefaults = false
        }
    }
}

/** The mapped packages grouped by what OSV is asked (one query per distinct package and version), and the skipped ones. */
internal fun mapPackages(
    packages: List<SbomPackage>,
    os: OsRelease?,
): Pair<Map<OsvMapping.Mapped, List<SbomPackage>>, List<SkippedPackage>> {
    val mapped = LinkedHashMap<OsvMapping.Mapped, MutableList<SbomPackage>>()
    val skipped = ArrayList<SkippedPackage>()
    for (pkg in packages) {
        when (val mapping = osvMapping(pkg, os)) {
            is OsvMapping.Mapped -> mapped.getOrPut(mapping) { ArrayList() } += pkg
            is OsvMapping.Unmapped -> skipped += SkippedPackage(pkg, mapping.reason)
        }
    }
    return mapped to skipped
}

/** Whether two OSV packages are the same package: same name (PyPI-normalized, ignoring case) in the same ecosystem family. */
internal fun sameOsvPackage(a: OsvPackage, b: OsvPackage): Boolean {
    val family = ecosystemFamily(a.ecosystem)
    if (family != ecosystemFamily(b.ecosystem)) return false
    return if (family == "pypi") normalizePythonName(a.name) == normalizePythonName(b.name) else a.name.equals(b.name, ignoreCase = true)
}

/**
 * The one-line verdict of a CVE check: the affected packages with their fixed versions, else how many matching packages
 * are at a fixed version, else that no package of [affectedPackages] is in the image ([searched] packages checked one
 * by one, when they were); [database] names who lists them.
 */
internal fun cveVerdict(
    id: String,
    affectedPackages: List<OsvPackage>,
    candidates: List<CveCandidate>,
    searched: Int?,
    database: String = "OSV",
): String {
    val affected = candidates.filter { it.affected }
    if (affected.isNotEmpty()) {
        return "$id: affected: " + affected.joinToString { c ->
            "${c.pkg.name} ${c.version}" +
                if (c.fixedVersions.isEmpty()) " (no fix listed)" else " (fixed in ${c.fixedVersions.joinToString(" / ")})"
        }
    }
    if (candidates.isNotEmpty()) {
        val packages = if (candidates.size == 1) "package is" else "packages are"
        return "$id: not affected: ${candidates.size} matching $packages at a fixed version"
    }
    val names = affectedPackages.map { it.name }.distinct()
    val listed = if (names.isEmpty()) {
        "$database names no affected package"
    } else {
        "none of the ${plural(names.size, "package")} $database lists as affected is in it: " + names.take(10).joinToString() +
            if (names.size > 10) ", ..." else ""
    }
    val checked = searched?.let { "; none of the ${plural(it, "package")} checked has it" }.orEmpty()
    return "$id: not present in the image ($listed$checked)"
}
