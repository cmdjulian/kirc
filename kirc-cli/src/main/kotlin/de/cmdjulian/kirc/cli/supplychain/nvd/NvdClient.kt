package de.cmdjulian.kirc.cli.supplychain.nvd

import de.cmdjulian.kirc.cli.service.userCacheDir
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.ArrayDeque
import java.util.HexFormat
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Raised when NVD cannot be reached or answers with an error. */
internal open class NvdException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Raised when NVD keeps refusing requests (HTTP 403, 429) after the retries: its rate limit was hit. */
internal class NvdRateLimitedException(message: String) : NvdException(message)

/**
 * A client of the NVD CVE API 2.0 (https://nvd.nist.gov/developers/vulnerabilities) on the JDK's [HttpClient].
 *
 * [apiKey] is sent as the `apiKey` header and raises NVD's rate limit from 5 to 50 requests per 30 seconds; the client
 * keeps below the limit itself, waiting with [sleep] when it would exceed it. Requests NVD refuses or fails transiently
 * (HTTP 403, 429, 502, 503, 504, a dropped connection) are retried up to [maxAttempts] times in all, after the `Retry-After` delay (at most
 * 30 seconds) or [backoffMillis] times the attempt; then a [NvdRateLimitedException] (403, 429) or [NvdException]
 * names the request. Answers are kept in [cache] (when given) and served from it while fresh, without counting against
 * the rate limit. [baseUrl] is the CVE API endpoint, injectable for tests and mirrors. Thread-safe.
 */
@Suppress("LongParameterList") // the endpoint, its credentials, the cache and the injectable time sources
internal class NvdClient(
    private val baseUrl: URI = DEFAULT_BASE_URL,
    private val apiKey: String? = null,
    private val cache: NvdCache? = null,
    httpClient: HttpClient? = null,
    private val maxAttempts: Int = 3,
    private val backoffMillis: Long = 6_000,
    private val requestTimeout: Duration = Duration.ofSeconds(120),
    private val sleep: (Long) -> Unit = Thread::sleep,
    clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val ownsClient = httpClient == null
    private val http: HttpClient = httpClient ?: HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()
    private val limiter = RateLimiter(if (apiKey.isNullOrBlank()) PUBLIC_LIMIT else KEY_LIMIT, RATE_WINDOW_MS, clock, sleep)

    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
    }

    /** Whether the client sends an API key. */
    val hasApiKey: Boolean get() = !apiKey.isNullOrBlank()

    /**
     * The CVEs NVD lists for every version of [product] (a CPE match string such as `cpe:2.3:a:oracle:jdk`, asked as
     * `virtualMatchString`), rejected ones left out, all pages of [PAGE_SIZE] read.
     */
    fun cvesFor(product: String): List<NvdCve> {
        val cves = ArrayList<NvdCve>()
        var start = 0
        var pages = 0
        while (true) {
            if (++pages > MAX_PAGES) throw NvdException("NVD kept paginating the CVEs of $product after $MAX_PAGES pages")
            val page = get("virtualMatchString=${encode(product)}&noRejected&resultsPerPage=$PAGE_SIZE&startIndex=$start")
            cves += page.vulnerabilities.map { it.cve }
            start += page.vulnerabilities.size
            if (page.vulnerabilities.isEmpty() || start >= page.totalResults) return cves
        }
    }

    /** The CVE [id] (`cveId`), or null when NVD has none. */
    fun cve(id: String): NvdCve? = get("cveId=${encode(id.trim().uppercase())}").vulnerabilities.firstOrNull()?.cve

    private fun get(query: String): NvdResponse {
        val uri = URI.create(baseUrl.toString().trimEnd('?') + "?" + query)
        val key = uri.toString()
        cache?.get(key)?.let { cached -> decodeOrNull(cached)?.let { return it } }
        val body = send(uri, query)
        val response = decodeOrNull(body) ?: throw NvdException("NVD returned an unreadable answer for ?$query")
        cache?.put(key, body)
        return response
    }

    private fun decodeOrNull(body: ByteArray): NvdResponse? = try {
        NvdJson.decodeFromString(NvdResponse.serializer(), String(body, Charsets.UTF_8))
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun send(uri: URI, query: String): ByteArray {
        val builder = HttpRequest.newBuilder(uri).timeout(requestTimeout).header("Accept", "application/json").GET()
        apiKey?.takeIf { it.isNotBlank() }?.let { builder.header("apiKey", it.trim()) }
        val request = builder.build()
        var attempt = 0
        while (true) {
            attempt++
            limiter.acquire()
            val response = try {
                http.send(request, HttpResponse.BodyHandlers.ofByteArray())
            } catch (e: HttpTimeoutException) {
                // a timeout already waited long enough
                throw NvdException("NVD request ?$query failed: ${e.message ?: e.toString()}", e)
            } catch (e: ConnectException) {
                // a refused connection finds no server
                throw NvdException("NVD request ?$query failed: ${e.message ?: e.toString()}", e)
            } catch (e: IOException) {
                // a dropped connection (reset, EOF) is worth another try
                if (attempt < maxAttempts) {
                    sleep(minOf(backoffMillis, CONNECTION_RETRY_MS) * attempt)
                    continue
                }
                throw NvdException("NVD request ?$query failed: ${e.message ?: e.toString()}", e)
            }
            val status = response.statusCode()
            when {
                status in 200..299 -> return response.body()

                status in RETRYABLE && attempt < maxAttempts -> sleep(retryDelay(response, attempt))

                status == 403 || status == 429 -> throw NvdRateLimitedException(
                    "NVD refused ?$query (HTTP $status) $attempt times, its rate limit was hit" +
                        if (hasApiKey) "" else "; an API key raises it (kirc system config set scan.nvdApiKey <KEY>)",
                )

                else -> {
                    // NVD explains a rejected request in the "message" header
                    val message = response.headers().firstValue("message").orElse(null)
                        ?: String(response.body(), Charsets.UTF_8).take(300).trim()
                    throw NvdException("NVD returned HTTP $status for ?$query" + if (message.isEmpty()) "" else ": $message")
                }
            }
        }
    }

    private fun retryDelay(response: HttpResponse<*>, attempt: Int): Long {
        val retryAfter = response.headers().firstValue("Retry-After").orElse(null)?.trim()?.toLongOrNull()
        return if (retryAfter != null) (retryAfter * 1000).coerceIn(0, MAX_RETRY_AFTER_MS) else backoffMillis * attempt
    }

    override fun close() {
        if (ownsClient) http.close()
    }

    companion object {
        /** The public NVD CVE API 2.0. */
        val DEFAULT_BASE_URL: URI = URI.create("https://services.nvd.nist.gov/rest/json/cves/2.0")

        /** The most CVEs NVD returns per page. */
        const val PAGE_SIZE = 2000
        private const val MAX_PAGES = 20
        private const val PUBLIC_LIMIT = 5
        private const val KEY_LIMIT = 50
        private const val RATE_WINDOW_MS = 30_000L
        private const val MAX_RETRY_AFTER_MS = 30_000L
        private val RETRYABLE = setOf(403, 429, 502, 503, 504)
        private const val CONNECTION_RETRY_MS = 1_000L

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("%3A", ":")
    }
}

/** At most [maxRequests] per [windowMillis] (a sliding window), waiting with [sleep] for the oldest to leave it. */
internal class RateLimiter(
    private val maxRequests: Int,
    private val windowMillis: Long,
    private val clock: () -> Long,
    private val sleep: (Long) -> Unit,
) {
    private val sent = ArrayDeque<Long>()

    /** Waits until one more request fits the window and records it. */
    @Synchronized
    fun acquire() {
        val now = clock()
        while (sent.isNotEmpty() && sent.peekFirst() <= now - windowMillis) sent.pollFirst()
        if (sent.size < maxRequests) {
            sent.addLast(now)
            return
        }
        // the oldest request leaves the window when the wait is over
        val due = sent.pollFirst() + windowMillis
        sleep(due - now)
        sent.addLast(maxOf(clock(), due))
    }
}

/**
 * NVD answers on disk under [dir], gzipped, one file per request URL (its SHA-256), fresh for [ttl]. Every error is
 * ignored: a cache that cannot be read or written only costs requests.
 */
internal class NvdCache(
    private val dir: Path,
    private val ttl: Duration = Duration.ofHours(24),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The cached answer for [key] while fresh, else null. */
    fun get(key: String): ByteArray? = try {
        val file = fileOf(key)
        if (!Files.isRegularFile(file) || clock() - Files.getLastModifiedTime(file).toMillis() > ttl.toMillis()) {
            null
        } else {
            GZIPInputStream(Files.newInputStream(file)).use { it.readAllBytes() }
        }
    } catch (_: IOException) {
        null
    }

    /** Stores [body] as the answer for [key]. */
    fun put(key: String, body: ByteArray) {
        try {
            Files.createDirectories(dir)
            val file = fileOf(key)
            val temp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
            try {
                GZIPOutputStream(Files.newOutputStream(temp)).use { it.write(body) }
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: IOException) {
            // a cache that cannot be written only costs requests
        }
    }

    private fun fileOf(key: String): Path {
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)))
        return dir.resolve("$hash.json.gz")
    }

    companion object {
        /** The cache directory of the user: `nvd` in [userCacheDir], or null without a home directory. */
        fun defaultDir(
            env: Map<String, String> = System.getenv(),
            userHome: String? = System.getProperty("user.home"),
            osName: String = System.getProperty("os.name").orEmpty(),
        ): Path? = userCacheDir(env, userHome, osName)?.resolve("nvd")
    }
}
