package de.cmdjulian.kirc.transport

import nl.altindag.ssl.SSLFactory
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.http.HttpClient
import java.net.http.HttpRequest.BodyPublisher
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodySubscriber
import java.net.http.HttpResponse.BodySubscribers
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.concurrent.withLock
import java.net.http.HttpRequest as JdkRequest

/**
 * [HttpTransport] on the JDK `java.net.http.HttpClient`.
 *
 * - HTTP/1.1 only, redirects are never followed, the client executor runs on virtual threads.
 * - Exchanges are spread over a small pool of `HttpClient`s, always picking the least busy one. Every `HttpClient`
 *   does its socket I/O on one selector thread, which limits a single client to roughly 1 GiB/s; the pool lets
 *   parallel blob transfers scale. Clients are created on demand, so sequential use needs only one.
 * - TLS, proxy and connect timeout are configured per transport, never through JVM-global system properties.
 *
 * Create it with [create] or [builder]; close it when done.
 */
public class JdkHttpTransport private constructor(builder: Builder) : HttpTransport {
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    private val poolSize = builder.clients
    private val connectTimeout = builder.connectTimeout
    private val sslContext = builder.buildSslContext()
    private val proxy = builder.proxy
    private val proxyAuthorization = builder.proxyAuthorization
    private val lock = ReentrantLock()

    @Volatile
    private var slots: List<Slot> = emptyList()

    @Volatile
    private var closed = false

    private class Slot(val client: HttpClient) {
        val inFlight = AtomicInteger()
    }

    @Throws(IOException::class, InterruptedException::class)
    override fun execute(request: HttpRequest): HttpResponse {
        check(!closed) { "transport is closed" }
        val slot = acquire()
        val caller = Thread.currentThread()
        val bodies = ConcurrentLinkedQueue<InterruptibleBody>()
        val bodyFailure = AtomicReference<Throwable>()
        val exchangeEnded = AtomicBoolean()
        val received = AtomicReference<BodySubscriber<InputStream>>()
        try {
            // built before sending: an invalid request is the caller's IllegalArgumentException, not a response error
            val jdkRequest = toJdk(request, caller, bodies, bodyFailure, exchangeEnded)
            val response = try {
                slot.client.send(jdkRequest) {
                    BodySubscribers.ofInputStream().also(received::set)
                }
            } catch (e: IllegalArgumentException) {
                // The JDK rethrows a failure of the exchange with the original as cause, e.g. the NumberFormatException
                // of a malformed Content-Length: a protocol error of the server, retried and reported as network error.
                if (e.cause !is IllegalArgumentException) throw e
                throw ProtocolException("invalid response from ${request.uri.redacted()}: ${e.message}").apply { initCause(e) }
            } catch (e: InterruptedException) {
                // send() cancels the exchange, which does nothing if its response arrived just before the interrupt:
                // close that response's body, or its connection stays open and the server keeps sending
                received.get()?.body?.toCompletableFuture()?.getNow(null)?.close()
                throw e
            } catch (e: IOException) {
                when (val failure = bodyFailure.get()) {
                    is InterruptedException -> throw failure
                    is RuntimeException -> throw failure
                    is Error -> throw failure
                }
                // a request body read noticed the interrupt (see InterruptibleBody)
                if (Thread.interrupted()) throw InterruptedException("interrupted while sending the request body").apply { initCause(e) }
                throw e
            } finally {
                // a body of known length is not read to its end, so the JDK does not close it
                exchangeEnded.set(true)
                while (true) {
                    val body = bodies.poll() ?: break
                    body.close()
                }
            }
            val headers = Headers.builder()
            response.headers().map().forEach { (name, values) ->
                // a value no request could carry is dropped rather than failing the whole response
                if (!name.startsWith(':')) values.filter(::isHeaderValue).forEach { headers.add(name, it) }
            }
            // The body is null when the proxy refused a CONNECT tunnel (e.g. 407); the response is the proxy's then.
            val body = response.body() ?: InputStream.nullInputStream()
            return HttpResponse(response.statusCode(), headers.build(), ResponseBody(body, slot))
        } catch (e: Throwable) {
            slot.inFlight.decrementAndGet()
            throw e
        }
    }

    /** The number of exchanges in flight per pooled client, for tests. */
    internal fun load(): List<Int> = slots.map { it.inFlight.get() }

    private fun acquire(): Slot {
        val current = slots
        val best = current.minByOrNull { it.inFlight.get() }
        if (best != null) {
            // Claim an idle client atomically, so two callers never both take the same one while others are idle.
            if (best.inFlight.compareAndSet(0, 1)) return best
            if (current.size >= poolSize) {
                best.inFlight.incrementAndGet()
                return best
            }
        }
        return lock.withLock {
            check(!closed) { "transport is closed" }
            val slot = if (slots.size < poolSize) Slot(newClient()).also { slots = slots + it } else slots.minBy { it.inFlight.get() }
            slot.inFlight.incrementAndGet()
            slot
        }
    }

    private fun newClient(): HttpClient {
        val builder = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(executor)
            .sslContext(sslContext)
        // a timeout too large for nanoseconds (ChronoUnit.FOREVER) means none, like the idle and response timeouts: the
        // JDK would fail every connect that does not finish at once with "long overflow"
        connectTimeout?.takeIf { it.saturatedNanos() < Long.MAX_VALUE }?.let(builder::connectTimeout)
        proxy?.let(builder::proxy)
        return builder.build()
    }

    private fun toJdk(
        request: HttpRequest,
        caller: Thread,
        bodies: MutableCollection<InterruptibleBody>,
        bodyFailure: AtomicReference<Throwable>,
        exchangeEnded: AtomicBoolean,
    ): JdkRequest {
        val builder =
            JdkRequest.newBuilder(request.uri).method(request.method, publisher(request.body, caller, bodies, bodyFailure, exchangeEnded))
        request.headers.toMap().forEach { (name, values) ->
            if (name.lowercase() !in MANAGED_HEADERS) values.forEach { builder.header(name, it) }
        }
        val contentType = request.body.contentType
        if (contentType != null && "Content-Type" !in request.headers) builder.header("Content-Type", contentType)
        if (proxyAuthorization != null && proxy != null && viaProxy(request)) {
            // The JDK sends Proxy-* headers only to the proxy, never to the target server.
            builder.setHeader("Proxy-Authorization", proxyAuthorization)
        }
        return builder.build()
    }

    private fun viaProxy(request: HttpRequest): Boolean = try {
        proxy!!.select(request.uri).any { it.type() != Proxy.Type.DIRECT }
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun publisher(
        body: RequestBody,
        caller: Thread,
        bodies: MutableCollection<InterruptibleBody>,
        bodyFailure: AtomicReference<Throwable>,
        exchangeEnded: AtomicBoolean,
    ): BodyPublisher = when (body) {
        is RequestBody.Empty -> BodyPublishers.noBody()

        is RequestBody.Bytes -> BodyPublishers.ofByteArray(body.bytes)

        is RequestBody.File -> BodyPublishers.ofFile(body.path)

        is RequestBody.Stream -> if (body.length == 0L) {
            body.opener.open().use { stream ->
                if (stream.read() >= 0) throw IOException("request body exceeded declared length 0")
            }
            BodyPublishers.ofByteArray(ByteArray(0))
        } else {
            // our chunk size, not the JVM-wide jdk.httpclient.bufsize of BodyPublishers.ofInputStream
            val stream = StreamBodyPublisher({
                val raw = try {
                    body.opener.open()
                } catch (e: Throwable) {
                    bodyFailure.compareAndSet(null, e)
                    throw e
                }
                val interruptible = InterruptibleBody(raw, caller, bodyFailure)
                bodies.add(interruptible)
                if (exchangeEnded.get() && bodies.remove(interruptible)) interruptible.close()
                interruptible
            })
            if (body.length == null) BodyPublishers.fromPublisher(stream) else BodyPublishers.fromPublisher(stream, body.length)
        }
    }

    /**
     * Rejects later exchanges, then aborts the running ones and releases all clients and their threads without waiting:
     * that happens on a virtual thread, as a caller may be a thread that must not block, such as a coroutine dispatcher
     * or a Reactor scheduler.
     */
    override fun close() {
        val toClose = lock.withLock {
            closed = true
            slots.also { slots = emptyList() }
        }
        // even shutdownNow waits, for a lock of the client's selector thread
        Thread.ofVirtual().name("kirc-transport-close").start {
            toClose.forEach { it.client.shutdownNow() }
            try {
                toClose.forEach { it.client.awaitTermination(Duration.ofSeconds(5)) }
            } catch (_: InterruptedException) {
                // nothing else to wait for: the executor is shut down below either way
            }
            executor.shutdownNow()
        }
    }

    /**
     * A request body that fails once [caller] is interrupted. The `HttpClient` may pull a body that is always readable
     * (a file, a fast stream) on the calling thread before it waits for the response, so without this check an
     * interrupt would only abort the exchange after the whole body was sent.
     *
     * [execute] closes it when the exchange ended; the `HttpClient` may still be reading it then (on another thread,
     * e.g. after an early response), so reads and closing exclude each other and nothing is read after closing.
     */
    private class InterruptibleBody(
        private val input: InputStream,
        private val caller: Thread,
        private val failure: AtomicReference<Throwable>,
    ) : InputStream() {
        private val closed = AtomicBoolean()
        private val inputClosed = AtomicBoolean()
        private val inFlight = AtomicInteger()

        override fun read(): Int = guarded { input.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = guarded { input.read(b, off, len) }

        override fun skip(n: Long): Long = guarded { input.skip(n) }

        override fun available(): Int = guarded { input.available() }

        override fun close() {
            closed.set(true)
            if (inFlight.get() == 0) closeInputOnce()
        }

        private fun closeInputOnce() {
            if (inputClosed.compareAndSet(false, true)) {
                try {
                    input.close()
                } catch (_: IOException) {
                    // best effort
                }
            }
        }

        private inline fun <T> guarded(block: () -> T): T {
            inFlight.incrementAndGet()
            try {
                if (closed.get()) throw IOException("request body closed: the exchange ended")
                if (caller.isInterrupted) throw InterruptedIOException("request cancelled: the calling thread was interrupted")
                return block()
            } catch (e: IOException) {
                throw e
            } catch (e: Throwable) {
                failure.compareAndSet(null, e)
                throw e
            } finally {
                if (inFlight.decrementAndGet() == 0 && closed.get()) {
                    closeInputOnce()
                }
            }
        }
    }

    /** Releases the pool slot on close and turns an interrupt during a read into `InterruptedException`. */
    private class ResponseBody(private val delegate: InputStream, private val slot: Slot) : InputStream() {
        private val closed = AtomicBoolean()

        override fun read(): Int = io { delegate.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = io { delegate.read(b, off, len) }

        override fun skip(n: Long): Long = io { delegate.skip(n) }

        override fun available(): Int = io { delegate.available() }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                slot.inFlight.decrementAndGet()
                delegate.close()
            }
        }

        private inline fun <T> io(block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            if (Thread.interrupted() || e.cause is InterruptedException) {
                close()
                throw InterruptedException("interrupted while reading the response body").apply { addSuppressed(e) }
            }
            throw e
        }
    }

    /** Configures a [JdkHttpTransport]. Not thread-safe. */
    public class Builder internal constructor() {
        internal var clients: Int = DEFAULT_CLIENTS
        internal var connectTimeout: Duration? = Duration.ofSeconds(30)
        private var sslContext: SSLContext? = null
        private var trustStore: KeyStore? = null
        private var trustedCertificates: List<X509Certificate> = emptyList()
        private var keyStore: KeyStore? = null
        private var keyPassword: CharArray? = null
        private var insecure = false
        private var insecureRegistries: RegistryHosts? = null
        internal var proxy: ProxySelector? = null
        internal var proxyAuthorization: String? = null

        /**
         * The maximum number of pooled `HttpClient`s; default `min(8, available processors)`. Use the number of
         * parallel blob transfers for maximum throughput, 1 to keep all connections in one client.
         */
        public fun clients(count: Int): Builder = apply {
            require(count >= 1) { "clients must be at least 1, was $count" }
            clients = count
        }

        /**
         * The TCP connect timeout, default 30 s; `null`, or a timeout too large for nanoseconds (beyond about 292 years,
         * e.g. `ChronoUnit.FOREVER`), waits as long as the operating system does.
         */
        public fun connectTimeout(timeout: Duration?): Builder = apply {
            require(timeout == null || (!timeout.isNegative && !timeout.isZero)) { "invalid connect timeout: $timeout" }
            connectTimeout = timeout
        }

        /** Uses [context] for TLS as is; overrides [trustStore], [trustedCertificates] and [keyStore]. */
        public fun sslContext(context: SSLContext): Builder = apply { sslContext = context }

        /** Trusts only the certificates in [store] instead of the JVM's default trust store. */
        public fun trustStore(store: KeyStore): Builder = apply { trustStore = store }

        /**
         * Trusts [certificates] in addition to the JVM's default trust store, like Docker's
         * `/etc/docker/certs.d/<host>/ca.crt`.
         */
        public fun trustedCertificates(certificates: Collection<X509Certificate>): Builder = apply {
            trustedCertificates = certificates.toList()
        }

        /** Presents the client certificate and key in [store] (mutual TLS). */
        public fun keyStore(store: KeyStore, password: CharArray): Builder = apply {
            keyStore = store
            keyPassword = password.copyOf()
        }

        /**
         * Accepts any server certificate and host name. Only for tests and registries on trusted networks: it makes
         * TLS connections open to man-in-the-middle attacks.
         */
        public fun insecureSkipTlsVerify(insecure: Boolean): Builder = apply { this.insecure = insecure }

        /**
         * Skips certificate and host name verification for the registries [hosts] considers insecure (loopback hosts
         * and those configured with [RegistryHosts.Builder.insecure]) and verifies all others, like the Docker
         * daemon does for its `insecure-registries`. Pass the same [RegistryHosts] the client uses. Cannot be
         * combined with [sslContext].
         */
        public fun insecureRegistries(hosts: RegistryHosts): Builder = apply { insecureRegistries = hosts }

        /** Routes requests through the proxies [selector] chooses; default: no proxy. */
        public fun proxy(selector: ProxySelector): Builder = apply { proxy = selector }

        /**
         * Authenticates at the proxy with Basic authentication. The `Proxy-Authorization` header is sent
         * preemptively, only to proxies, never to registries.
         *
         * **Limitation for `https` targets** (almost every registry): the JDK client tunnels them with `CONNECT` and
         * strips Basic proxy credentials from it while the JVM-wide system property
         * `jdk.http.auth.tunneling.disabledSchemes` disables `Basic`, which it does by default. Such proxies answer
         * 407 then. To use them, start the JVM with `-Djdk.http.auth.tunneling.disabledSchemes=` (kirc never changes
         * system properties itself). Plain `http` targets work without it.
         *
         * A JDK `Authenticator` is deliberately not used: it is subject to the same `CONNECT` restriction and makes
         * the client fail with "No credentials provided" on a registry's `Basic` 401 instead of returning it.
         */
        public fun proxyCredentials(username: String, password: CharArray): Builder = apply {
            val encoded = Base64.getEncoder().encodeToString("$username:${String(password)}".encodeToByteArray())
            proxyAuthorization = "Basic $encoded"
        }

        /** Creates the transport. */
        public fun build(): JdkHttpTransport = JdkHttpTransport(this)

        private fun usesDefaultSslConfig(selective: RegistryHosts?): Boolean =
            !insecure && selective == null && trustStore == null && trustedCertificates.isEmpty() && keyStore == null

        internal fun buildSslContext(): SSLContext {
            sslContext?.let {
                check(insecureRegistries == null) { "insecureRegistries cannot be combined with a custom sslContext" }
                return it
            }
            val selective = insecureRegistries
            if (usesDefaultSslConfig(selective)) {
                return SSLContext.getDefault()
            }
            val builder = SSLFactory.builder()
            when {
                insecure -> builder.withTrustingAllCertificatesWithoutValidation()
                trustStore != null -> builder.withTrustMaterial(trustStore)
                trustedCertificates.isNotEmpty() -> builder.withDefaultTrustMaterial().withTrustMaterial(trustedCertificates)
                else -> builder.withDefaultTrustMaterial()
            }
            keyStore?.let { store ->
                builder.withIdentityMaterial(store, keyPassword ?: CharArray(0))
            }
            val factory = builder.build()
            if (insecure || selective == null) {
                return factory.sslContext
            }
            val verifying = factory.trustManager.orElseThrow {
                IllegalStateException("no X509ExtendedTrustManager available to combine with insecureRegistries")
            }
            return SSLFactory.builder()
                .withTrustMaterial(SelectiveTrustManager(verifying, selective))
                .apply {
                    keyStore?.let { store -> withIdentityMaterial(store, keyPassword ?: CharArray(0)) }
                }
                .build()
                .sslContext
        }
    }

    /**
     * Skips verification for the hosts [hosts] considers insecure and lets [verifying] (which also checks the host
     * name) verify all others. The JDK client passes the `SSLEngine`, whose peer host and port name the server.
     */
    private class SelectiveTrustManager(private val verifying: X509ExtendedTrustManager, private val hosts: RegistryHosts) :
        X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            verifying.checkClientTrusted(chain, authType)

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
            verifying.checkClientTrusted(chain, authType, socket)

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
            verifying.checkClientTrusted(chain, authType, engine)

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
            verifying.checkServerTrusted(chain, authType)

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
            val session = (socket as? SSLSocket)?.handshakeSession
            if (session == null || !hosts.isInsecure(session.peerHost, session.peerPort)) {
                verifying.checkServerTrusted(chain, authType, socket)
            }
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
            if (engine == null || !hosts.isInsecure(engine.peerHost, engine.peerPort)) {
                verifying.checkServerTrusted(chain, authType, engine)
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = verifying.acceptedIssuers
    }

    public companion object {
        private val DEFAULT_CLIENTS = minOf(8, Runtime.getRuntime().availableProcessors())

        // Set by the JDK client itself; it rejects them in request headers.
        private val MANAGED_HEADERS = setOf("connection", "content-length", "expect", "host", "upgrade")

        /** Creates a transport with the defaults: JVM trust store, no proxy, 30 s connect timeout. */
        @JvmStatic
        public fun create(): JdkHttpTransport = Builder().build()

        /** Returns a builder to configure TLS, proxy, connect timeout and the client pool. */
        @JvmStatic
        public fun builder(): Builder = Builder()
    }
}
