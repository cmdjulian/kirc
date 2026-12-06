package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.JdkHttpTransport
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.respond
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldNotBeNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * [RegistryClient.close] with a caller-supplied transport ([RegistryClient.Builder.transport], the documented way to
 * configure custom TLS): running calls must be aborted and later calls must not run without timeouts.
 */
@Timeout(60)
class RegistryClientCloseTest {
    private val server = TestServer.http()
    private val registry = Registry(server.authority)
    private val transport = JdkHttpTransport.builder().build()
    private val release = CountDownLatch(1)
    private val received = CountDownLatch(1)

    init {
        // the registry accepts the request but never answers (stalled connection) until the test ends
        server.handler = { exchange ->
            received.countDown()
            release.await()
            exchange.respond(200)
        }
    }

    @AfterEach
    fun cleanup() {
        release.countDown()
        transport.close()
        server.close()
    }

    private fun client(responseTimeout: Duration? = Duration.ofMillis(300)): RegistryClient = RegistryClient.builder()
        .transport(transport)
        .registryHosts(RegistryHosts.builder().endpoint(registry, server.base).build())
        .maxAttempts(1)
        .apply { if (responseTimeout != null) responseTimeout(responseTimeout) }
        .build()

    private fun pingInBackground(client: RegistryClient, outcome: AtomicReference<Any>): Thread = Thread.ofVirtual().start {
        outcome.set(runCatching { client.ping(registry) }.fold({ it }, { it }))
    }

    @Test
    fun `close aborts a running call of a client with a caller-supplied transport`() {
        // default 5 min response timeout, so only close() can end the call within the wait below
        val client = client(responseTimeout = null)
        val outcome = AtomicReference<Any>()
        val call = pingInBackground(client, outcome)
        received.await()

        client.close() // KDoc: "Running calls are aborted."

        call.join(Duration.ofSeconds(10))
        call.isAlive.shouldBeFalse()
        outcome.get().shouldNotBeNull()
    }

    @Test
    fun `a call after close does not run forever without timeouts`() {
        val client = client()
        client.close()

        val outcome = AtomicReference<Any>()
        val call = pingInBackground(client, outcome)

        // either rejected right away, or at least aborted by the 300 ms response timeout; the watchdog is gone though
        call.join(Duration.ofSeconds(10))
        call.isAlive.shouldBeFalse()
        outcome.get().shouldNotBeNull()
    }
}
