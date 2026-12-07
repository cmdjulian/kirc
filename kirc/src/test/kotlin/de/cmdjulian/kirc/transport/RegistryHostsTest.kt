package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.RequestTimeoutException
import de.cmdjulian.kirc.auth.Authorizer
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.model.Registry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.or
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.beInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.time.Duration
import javax.net.ssl.SSLContext

@Timeout(60)
class RegistryHostsTest {
    private val closeables = ArrayList<AutoCloseable>()

    private fun <T : AutoCloseable> T.closeLater(): T = also { closeables += it }

    @AfterEach
    fun closeAll() {
        closeables.asReversed().forEach { it.close() }
    }

    @Test
    fun `Docker Hub is served at registry-1 and never insecure`() {
        val hosts = RegistryHosts.builder().insecure("docker.io").build()

        hosts.endpoints(Registry("docker.io")).shouldContainExactly(URI("https://registry-1.docker.io"))
        hosts.endpoints(Registry("index.docker.io")).shouldContainExactly(URI("https://registry-1.docker.io"))
        hosts.isInsecure(Registry("docker.io")).shouldBeFalse()
    }

    @Test
    fun `secure registries are reached over https only`() {
        RegistryHosts.DEFAULT.endpoints(Registry("ghcr.io")).shouldContainExactly(URI("https://ghcr.io"))
        RegistryHosts.DEFAULT.endpoints(Registry("myregistry:5000")).shouldContainExactly(URI("https://myregistry:5000"))
        RegistryHosts.DEFAULT.isInsecure(Registry("myregistry:5000")).shouldBeFalse()
        RegistryHosts.DEFAULT.isInsecure(Registry("128.0.0.1")).shouldBeFalse()
        RegistryHosts.DEFAULT.isInsecure(Registry("localhost.example.com")).shouldBeFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["localhost", "localhost:5000", "LOCALHOST:5000", "127.0.0.1", "127.1.2.3:5000", "[::1]", "[::1]:5000"])
    fun `loopback registries are insecure and fall back to http`(name: String) {
        val registry = Registry(name)

        RegistryHosts.DEFAULT.isInsecure(registry).shouldBeTrue()
        RegistryHosts.DEFAULT.endpoints(registry).shouldContainExactly(URI("https://${registry.value}"), URI("http://${registry.value}"))
    }

    @Test
    fun `configured insecure registries match exactly, case-insensitively`() {
        val hosts = RegistryHosts.builder().insecure("MyRegistry:5000").insecure(Registry("plain.example")).build()

        hosts.isInsecure(Registry("myregistry:5000")).shouldBeTrue()
        hosts.isInsecure(Registry("myregistry")).shouldBeFalse()
        hosts.isInsecure(Registry("myregistry:5001")).shouldBeFalse()
        hosts.endpoints(Registry("plain.example")).shouldContainExactly(URI("https://plain.example"), URI("http://plain.example"))
    }

    @Test
    fun `TLS peers are matched against insecure registries`() {
        val hosts = RegistryHosts.builder().insecure("myregistry:5000").insecure("plain.example").build()

        hosts.isInsecure("myregistry", 5000).shouldBeTrue()
        hosts.isInsecure("MYREGISTRY", 5000).shouldBeTrue()
        hosts.isInsecure("myregistry", 443).shouldBeFalse()
        hosts.isInsecure("plain.example", 443).shouldBeTrue()
        hosts.isInsecure("plain.example", 8443).shouldBeFalse()
        hosts.isInsecure("127.0.0.1", 1234).shouldBeTrue()
        hosts.isInsecure("::1", 1234).shouldBeTrue()
        hosts.isInsecure("localhost", 443).shouldBeTrue()
        hosts.isInsecure("ghcr.io", 443).shouldBeFalse()
        hosts.isInsecure(null, 443).shouldBeFalse()
    }

    @Test
    fun `endpoint overrides replace the endpoints of a registry`() {
        val hosts = RegistryHosts.builder()
            .endpoint("docker.io", URI("https://mirror.example/"))
            .endpoint(Registry("docker.io"), URI("HTTP://backup.example:8080"))
            .build()

        hosts.endpoints(Registry("docker.io")).shouldContainExactly(URI("https://mirror.example"), URI("http://backup.example:8080"))
        hosts.endpoints(Registry("ghcr.io")).shouldContainExactly(URI("https://ghcr.io"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["ftp://host", "https://host/path", "https://host?q=1", "https://user:pw@host", "host:5000", "https:///x"])
    fun `invalid endpoint URIs are rejected`(uri: String) {
        shouldThrow<IllegalArgumentException> {
            RegistryHosts.builder().endpoint("ghcr.io", URI(uri))
        }.message shouldNotContain "pw"
    }

    @ParameterizedTest
    @ValueSource(strings = ["foo.123:5000", "300.1.1.1", "host:99999999999"])
    fun `a registry name java net URI cannot address is rejected with a KircException`(name: String) {
        val registry = Registry(name)
        shouldThrow<InvalidReferenceException> { RegistryHosts.DEFAULT.endpoints(registry) }.reference shouldBe name

        val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(2)).build().closeLater()
        shouldThrow<InvalidReferenceException> { registryHttp(transport, RegistryHosts.DEFAULT).endpoint(registry) }
    }

    @Test
    fun `an origin of a URI without host is rejected with a descriptive message`() {
        shouldThrow<IllegalArgumentException> { HttpExecutor.Origin.of(URI("https://foo.123:5000")) }
            .message shouldBe "URI has no server-based host: https://foo.123:5000"
    }

    private fun registryHttp(transport: HttpTransport, hosts: RegistryHosts): RegistryHttp {
        val http = HttpExecutor(transport, HttpExecutorTest.FAST.copy(maxAttempts = 1)).closeLater()
        return RegistryHttp(http, Authorizer(http, CredentialProvider.anonymous()), hosts)
    }

    @Test
    fun `an insecure registry falls back from https to http and the endpoint is cached`() {
        val server = TestServer.http().closeLater()
        server.handler = { it.respond(200) }
        val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(2)).build().closeLater()
        val registryHttp = registryHttp(transport, RegistryHosts.DEFAULT)
        val registry = Registry(server.authority)

        registryHttp.endpoint(registry) shouldBe server.base
        registryHttp.endpoint(registry) shouldBe server.base
        registryHttp.uri(registry, "/v2/a/tags/list") shouldBe server.uri("/v2/a/tags/list")

        // the TLS attempt never reached the handler; the http ping did, once
        server.requests.map { it.path }.shouldContainExactly("/v2/")
    }

    @Test
    fun `a secure registry does not fall back to http`() {
        val server = TestServer.http().closeLater()
        server.handler = { it.respond(200) }
        val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(2)).build().closeLater()
        // a registry that is not insecure, served by the plain http test server
        val hosts = RegistryHosts.builder().endpoint("secure.example", URI("https://127.0.0.1:${server.port}")).build()

        // the TLS handshake with a plain http server fails or times out, depending on what the server makes of it
        shouldThrowAny {
            registryHttp(transport, hosts).endpoint(Registry("secure.example"))
        } should (beInstanceOf<NetworkException>() or beInstanceOf<RequestTimeoutException>())
        server.requests.shouldBeEmpty()
    }

    @Test
    fun `https to an insecure registry skips certificate verification with insecureRegistries`() {
        val tls = TestServer.https(TestServer.keyStore("server.p12")).closeLater()
        tls.handler = { it.respond(200) }
        val registry = Registry(tls.authority)
        val verifying = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(2)).build().closeLater()
        val skipping = JdkHttpTransport.builder().insecureRegistries(RegistryHosts.DEFAULT).build().closeLater()

        // without it, the self-signed certificate fails and the http fallback finds no plain http server
        shouldThrowAny {
            registryHttp(verifying, RegistryHosts.DEFAULT).endpoint(registry)
        } should (beInstanceOf<NetworkException>() or beInstanceOf<RequestTimeoutException>())

        registryHttp(skipping, RegistryHosts.DEFAULT).endpoint(registry) shouldBe tls.base
        tls.requests.map { it.path }.shouldContainExactly("/v2/")
    }

    @Test
    fun `insecureRegistries cannot be combined with a custom SSLContext`() {
        shouldThrow<IllegalStateException> {
            JdkHttpTransport.builder().sslContext(SSLContext.getDefault()).insecureRegistries(RegistryHosts.DEFAULT).build()
        }
    }
}
