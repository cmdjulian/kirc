package de.cmdjulian.kirc.transport

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.inspectors.forAll
import io.kotest.inspectors.forNone
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class JdkHttpTransportTest : HttpTransportContract() {
    override fun transport(): HttpTransport = JdkHttpTransport.create()

    override fun transport(trustStore: KeyStore): HttpTransport = JdkHttpTransport.builder().trustStore(trustStore).build()

    override fun insecureTransport(): HttpTransport = JdkHttpTransport.builder().insecureSkipTlsVerify(true).build()

    @Test
    fun `concurrent exchanges are spread over the client pool`() {
        val server = TestServer.http().closeLater()
        val transport = JdkHttpTransport.builder().clients(4).build().closeLater()
        val arrived = CountDownLatch(4)
        val release = CountDownLatch(1)
        server.handler = { exchange ->
            arrived.countDown()
            release.await(20, TimeUnit.SECONDS)
            exchange.respond(200, "ok")
        }

        Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            val results =
                List(4) {
                    threads.submit<String> {
                        transport.execute(HttpRequest("GET", server.uri("/$it"))).use { r -> r.body.readAllBytes().decodeToString() }
                    }
                }
            arrived.await(20, TimeUnit.SECONDS).shouldBeTrue()
            transport.load().shouldContainExactly(1, 1, 1, 1)
            release.countDown()
            results.map { it.get() }.shouldContainOnly("ok")
        }
        transport.load().shouldContainExactly(0, 0, 0, 0)
    }

    @Test
    fun `sequential exchanges use a single client`() {
        val server = TestServer.http().closeLater()
        server.handler = { it.respond(200, "ok") }
        val transport = JdkHttpTransport.builder().clients(8).build().closeLater()

        repeat(5) { transport.execute(HttpRequest("GET", server.uri("/"))).use { response -> response.body.readAllBytes() } }

        transport.load().shouldContainExactly(0)
    }

    @Test
    fun `a full pool shares the least busy client`() {
        val server = TestServer.http().closeLater()
        server.handler = { it.respond(200, "ok") }
        val transport = JdkHttpTransport.builder().clients(2).build().closeLater()

        val open = List(3) { transport.execute(HttpRequest("GET", server.uri("/$it"))) }
        transport.load().shouldContainExactlyInAnyOrder(2, 1)
        open.forEach { it.close() }
        transport.load().shouldContainExactly(0, 0)
    }

    @Test
    fun `requests go through the proxy with proxy credentials`() {
        val proxy = TestServer.http().closeLater()
        val expected = "Basic " + Base64.getEncoder().encodeToString("proxyuser:proxypass".encodeToByteArray())
        proxy.handler = { exchange ->
            if (exchange.requestHeaders.getFirst("Proxy-Authorization") != expected) {
                exchange.respond(407, "", "Proxy-Authenticate" to "Basic realm=\"proxy\"")
            } else {
                exchange.respond(200, "via proxy")
            }
        }
        val transport = JdkHttpTransport.builder()
            .proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", proxy.port)))
            .proxyCredentials("proxyuser", "proxypass".toCharArray())
            .build().closeLater()

        transport.execute(HttpRequest("GET", URI("http://registry.invalid/v2/"))).use { response ->
            response.status shouldBe 200
            response.body.readAllBytes().decodeToString() shouldBe "via proxy"
        }
        proxy.requests.last().uri.toString() shouldBe "http://registry.invalid/v2/"
    }

    @Test
    fun `registry 401 responses pass through a proxy with credentials`() {
        val proxy = TestServer.http().closeLater()
        proxy.handler = { exchange ->
            if (exchange.requestHeaders.getFirst("Proxy-Authorization") == null) {
                exchange.respond(407, "", "Proxy-Authenticate" to "Basic realm=\"proxy\"")
            } else {
                exchange.respond(401, "", "WWW-Authenticate" to "Basic realm=\"registry\"")
            }
        }
        val transport = JdkHttpTransport.builder()
            .proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", proxy.port)))
            .proxyCredentials("proxyuser", "proxypass".toCharArray())
            .build().closeLater()

        transport.execute(HttpRequest("GET", URI("http://registry.invalid/v2/"))).use { response ->
            response.status shouldBe 401
            response.headers["WWW-Authenticate"] shouldBe "Basic realm=\"registry\""
        }
        proxy.requests shouldHaveSize 1
    }

    @Test
    fun `https targets are tunneled through the proxy with CONNECT`() {
        val tls = TestServer.https(TestServer.keyStore("server.p12")).closeLater()
        tls.handler = { it.respond(200, "tunneled") }
        val proxy = ConnectProxy().closeLater()
        val transport = JdkHttpTransport.builder()
            .trustStore(TestServer.trustStore("server.p12"))
            .proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", proxy.port)))
            .build().closeLater()

        transport.execute(HttpRequest("GET", URI("https://localhost:${tls.port}/v2/"))).use { response ->
            response.status shouldBe 200
            response.body.readAllBytes().decodeToString() shouldBe "tunneled"
        }
        proxy.requests.single().first() shouldBe "CONNECT localhost:${tls.port} HTTP/1.1"
    }

    /**
     * Documents a JDK limitation (see [JdkHttpTransport.Builder.proxyCredentials]): while the JVM-wide
     * `jdk.http.auth.tunneling.disabledSchemes` disables Basic (the default), the JDK strips Basic proxy credentials
     * from `CONNECT`, so an authenticating proxy answers 407 for `https` targets. If this test starts failing, the
     * JDK lifted the restriction (or the property is set) and the KDoc can be updated.
     */
    @Test
    fun `known limitation - Basic proxy credentials are not sent with CONNECT by default`() {
        val expected = "Basic " + Base64.getEncoder().encodeToString("proxyuser:proxypass".encodeToByteArray())
        val proxy = ConnectProxy(requiredAuthorization = expected).closeLater()
        val transport = JdkHttpTransport.builder()
            .proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", proxy.port)))
            .proxyCredentials("proxyuser", "proxypass".toCharArray())
            .build().closeLater()
        val disabled = System.getProperty("jdk.http.auth.tunneling.disabledSchemes", "Basic")
        Assumptions.assumeTrue(disabled.split(',').any { it.trim().equals("Basic", ignoreCase = true) })

        transport.execute(HttpRequest("GET", URI("https://registry.invalid/v2/"))).use { response ->
            response.status shouldBe 407
        }
        proxy.requests.first().forNone { it.lowercase() shouldStartWith "proxy-authorization" }
    }

    @Test
    fun `proxy credentials are never sent to servers reached directly`() {
        val server = TestServer.http().closeLater()
        server.handler = { it.respond(200) }
        val direct = object : ProxySelector() {
            override fun select(uri: URI) = listOf(Proxy.NO_PROXY)

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        val withoutProxy = JdkHttpTransport.builder().proxyCredentials("u", "p".toCharArray()).build().closeLater()
        val directSelector = JdkHttpTransport.builder().proxy(direct).proxyCredentials("u", "p".toCharArray()).build().closeLater()

        withoutProxy.execute(HttpRequest("GET", server.uri("/v2/"))).close()
        directSelector.execute(HttpRequest("GET", server.uri("/v2/"))).close()

        server.requests.shouldHaveSize(2).forAll { it.headers["Proxy-Authorization"].shouldBeNull() }
    }

    @Test
    fun `trusted certificates extend the default trust store`() {
        val tls = TestServer.https(TestServer.keyStore("server.p12")).closeLater()
        tls.handler = { it.respond(200, "secure") }
        val certificate = TestServer.keyStore("server.p12").getCertificate("server") as X509Certificate
        val transport = JdkHttpTransport.builder().trustedCertificates(listOf(certificate)).build().closeLater()

        transport.execute(HttpRequest("GET", tls.uri("/v2/"))).use { it.status shouldBe 200 }
    }

    @Test
    fun `closed transports reject requests`() {
        val transport = JdkHttpTransport.builder().connectTimeout(Duration.ofSeconds(1)).build()
        transport.close()

        shouldThrow<IllegalStateException> { transport.execute(HttpRequest("GET", URI("http://127.0.0.1:1/"))) }
    }

    @Test
    fun `invalid settings are rejected`() {
        shouldThrow<IllegalArgumentException> { JdkHttpTransport.builder().clients(0) }
        shouldThrow<IllegalArgumentException> { JdkHttpTransport.builder().connectTimeout(Duration.ZERO) }
    }
}
