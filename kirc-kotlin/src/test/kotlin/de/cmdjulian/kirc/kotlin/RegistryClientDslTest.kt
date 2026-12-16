package de.cmdjulian.kirc.kotlin

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.RecordingTransport
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Path
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import java.time.Duration as JavaDuration

/**
 * The configuration DSL drives [RegistryClient.Builder]: a client configured with the DSL behaves like one configured
 * with the builder against the same servers (credentials, hosts, user agent, retries, timeouts, transfers), and invalid
 * values are rejected by the builder.
 */
@Timeout(60)
class RegistryClientDslTest {
    private val servers = List(2) { TestServer.http() }
    private val first = servers[0]
    private val second = servers[1]

    @AfterEach
    fun close() = servers.forEach(TestServer::close)

    private fun repository(server: TestServer) = RepositoryRef(Registry(server.authority), Repository("app"))

    /** Tags behind Basic authentication of [username]; [failures] more 503s first for authenticated requests. */
    private fun TestServer.protect(username: String, failures: Int = 0) {
        var failed = 0
        handler = { exchange ->
            val authorization = exchange.requestHeaders.getFirst("Authorization")
            when {
                authorization != basic(username) -> exchange.respond(401, "", "WWW-Authenticate" to "Basic realm=\"test\"")
                failed++ < failures -> exchange.respond(503)
                else -> exchange.json(200, """{"name":"app","tags":["v1"]}""")
            }
        }
    }

    private fun basic(username: String) = "Basic " + Base64.getEncoder().encodeToString("$username:secret".encodeToByteArray())

    /** What a server saw: method, path, `Authorization` and `User-Agent` of every request. */
    private fun TestServer.seen() = requests.map { listOf(it.method, it.path, it.headers["Authorization"], it.headers["User-Agent"]) }

    private fun hosts() = RegistryHosts.builder().apply { servers.forEach { endpoint(it.authority, it.base) } }.build()

    @Test
    fun `a DSL client reads blobs through its blob cache`() {
        val content = "cached".encodeToByteArray()
        val cache = object : BlobCache {
            override fun open(repository: RepositoryRef, descriptor: Descriptor): InputStream? =
                if (descriptor.digest == Digest.of(content)) ByteArrayInputStream(content) else null

            override fun writer(repository: RepositoryRef, descriptor: Descriptor): BlobCache.Writer? = null

            override fun invalidate(repository: RepositoryRef, descriptor: Descriptor) = Unit
        }

        RegistryClient {
            hosts { endpoint(first.authority, first.base) }
            blobCache = cache
        }.use { client ->
            client.blob(repository(first), Digest.of(content)).use { it.readAllBytes() } shouldBe content
        }

        withClue("the cache answered, the registry was not asked") { first.requests.shouldHaveSize(0) }
    }

    @Test
    fun `a DSL client sends what a builder client sends`() {
        first.protect("bot", failures = 1)
        val dsl = RegistryClient {
            credentials { registry(first.authority) { basic("bot", "secret") } }
            hosts {
                endpoint(first.authority, first.base)
                endpoint(second.authority, second.base.toString())
            }
            userAgent = "dsl-test/1"
            maxAttempts = 2
            transfers {
                maxParallel = 7
                chunkSize = 1024
            }
            timeouts {
                connect = 10.seconds
                idle = 1.minutes
                response = Duration.INFINITE
            }
        }
        val builder = RegistryClient.builder()
            .credentials(first.authority, Credentials.basic("bot", "secret"))
            .registryHosts(hosts())
            .userAgent("dsl-test/1")
            .maxAttempts(2)
            .maxParallelTransfers(7)
            .chunkSize(1024)
            .connectTimeout(JavaDuration.ofSeconds(10))
            .idleTimeout(JavaDuration.ofMinutes(1))
            .responseTimeout(null)
            .build()

        val seen = listOf(dsl, builder).map { client ->
            client.use {
                first.requests.clear()
                first.protect("bot", failures = 1)
                it.tags(repository(first)).shouldContainExactly("v1")
                it.maxParallelTransfers shouldBe 7
                first.seen()
            }
        }

        withClue("401, 503 retried, 200") { seen.first() shouldHaveSize 3 }
        seen.first()[1][2] shouldBe basic("bot")
        seen.first()[1][3] shouldBe "dsl-test/1"
        seen.first() shouldBe seen.last()
    }

    @Test
    fun `per-registry credentials come first, then the sources in order`(@TempDir dir: Path) {
        first.protect("first")
        second.protect("any")
        RegistryClient {
            hosts(hosts())
            credentials {
                anyRegistry { basic("any", "secret") }
                registry(first.authority) { basic("first", "secret") }
            }
        }.use { client ->
            client.tags(repository(first)).shouldContainExactly("v1")
            client.tags(repository(second)).shouldContainExactly("v1")
        }

        // the Docker config, added before the fallback for every registry, wins for the registry it knows
        val config = dir.resolve("config.json")
        DockerConfig.of(second.authority, Credentials.basic("docker", "secret")).write(config)
        first.protect("any")
        second.protect("docker")
        RegistryClient {
            hosts(hosts())
            credentials {
                dockerConfig(config)
                anyRegistry(Credentials.basic("any", "secret"))
            }
        }.use { client ->
            client.tags(repository(first)).shouldContainExactly("v1")
            client.tags(repository(second)).shouldContainExactly("v1")
        }

        // a provider alone, and blocks that add up
        second.protect("provided")
        RegistryClient {
            hosts { endpoint(second.authority, second.base) }
            credentials { provider(CredentialProvider.of(second.authority, Credentials.basic("provided", "secret"))) }
        }.use { it.tags(repository(second)).shouldContainExactly("v1") }
        first.protect("first")
        RegistryClient {
            hosts(hosts())
            credentials { registry(Registry(first.authority), Credentials.basic("first", "secret")) }
            credentials { registry(second.authority, Credentials.basic("provided", "secret")) }
        }.use { client ->
            client.tags(repository(first)).shouldContainExactly("v1")
            client.tags(repository(second)).shouldContainExactly("v1")
        }
    }

    @Test
    fun `the credentials factory creates every kind`() {
        val created = mutableListOf<Credentials>()
        RegistryClient {
            credentials {
                registry("a.example") { basic("user", "password").also(created::add) }
                registry("b.example") { identityToken("token").also(created::add) }
                registry("c.example") { identityToken("user", "token").also(created::add) }
                registry("d.example") { registryToken("token").also(created::add) }
                registry("e.example") { anonymous().also(created::add) }
            }
        }.close()

        created.shouldContainExactly(
            Credentials.Basic("user", "password"),
            Credentials.IdentityToken("token"),
            Credentials.IdentityToken("user", "token"),
            Credentials.RegistryToken("token"),
            Credentials.Anonymous,
        )
    }

    @Test
    fun `the transport is used and the idle timeout applies`() {
        first.handler = { exchange -> stall(exchange) }
        RecordingTransport().use { transport ->
            RegistryClient {
                transport(transport)
                hosts { endpoint(first.authority, first.base) }
                maxAttempts = 1
                timeouts { idle = 300.milliseconds }
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                shouldThrowAny { client.tags(repository(first)) }
                start.elapsedNow() shouldBeLessThan 10.seconds
            }
            transport.threads.shouldNotBeEmpty()
        }
    }

    private fun stall(exchange: HttpExchange) {
        // headers and the first bytes flushed, so the client waits for the body (idle), not for headers (response)
        exchange.sendResponseHeaders(200, 100)
        exchange.responseBody.write("{".encodeToByteArray())
        exchange.responseBody.flush()
        Thread.sleep(30_000)
    }

    @Test
    fun `invalid values are rejected by the builder`() {
        shouldThrow<IllegalArgumentException> { RegistryClient { transfers { maxParallel = 0 } } }.message shouldContain
            "maxParallelTransfers"
        shouldThrow<IllegalArgumentException> { RegistryClient { transfers { chunkSize = 0 } } }.message shouldContain "chunk size"
        shouldThrow<IllegalArgumentException> { RegistryClient { hosts { endpoint("a.example", "https://b.example/path") } } }
        shouldThrow<IllegalArgumentException> {
            RegistryClient {
                hosts(RegistryHosts.DEFAULT)
                hosts { insecure("a.example") }
            }
        }.message shouldContain "exclude"
        shouldThrow<IllegalArgumentException> {
            RegistryClient {
                credentials {
                    registry("a.example") { anonymous() }
                    registry("a.example") { anonymous() }
                }
            }
        }.message shouldContain "twice"
    }

    // V69: a base URI that is no URI is an IllegalArgumentException like any other invalid value, without the secret
    @Test
    fun `a base URI string that does not parse is rejected without echoing its user info`() {
        val error = shouldThrow<IllegalArgumentException> {
            RegistryClient { hosts { endpoint("registry.example.com", "https://bot:s3cr3t@mirror .example.com") } }
        }
        error.message shouldNotContain "s3cr3t"
        error.cause?.message.orEmpty() shouldNotContain "s3cr3t"
    }

    @Test
    fun `an empty block gives the builder defaults`() {
        RegistryClient {}.use { it.maxParallelTransfers shouldBe RegistryClient.create().use(RegistryClient::maxParallelTransfers) }
    }
}
