package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.JdkHttpTransport
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * In a registry-to-registry copy the source blob `GET` is issued by the destination request body's opener, which the
 * JDK `HttpClient` runs on its executor. If the copy is cancelled while that `GET` waits for headers, the stream it
 * opens later must still be closed (connection aborted, pool slot released).
 */
@Timeout(60)
class CopySourceStreamLeakTest {
    @Test
    fun `a source stream opened after the copy was interrupted is closed`() {
        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                val bytes = Random.nextBytes(1024 * 1024)
                val layer = TestLayer(bytes, Digest.of(bytes), MediaTypes.OCI_LAYER_TAR)
                source.put("src", ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer)), "v1")
                val digest = Digest.of(bytes)

                val requested = CountDownLatch(1)
                val release = CountDownLatch(1)
                val aborted = CountDownLatch(1)
                source.blobGet = { _, d, exchange ->
                    if (d == digest) {
                        requested.countDown()
                        // slow headers, e.g. a redirect to slow object storage
                        release.await()
                        TransferTest.dribble(exchange, bytes.size.toLong(), aborted)
                    }
                    d == digest
                }

                // every destination request needs a new connection, so the JDK sends the upload body (and calls its
                // opener, which issues the source GET) on its executor after connecting, not on the transfer worker
                val registryHandler = destination.server.handler
                destination.server.handler = { exchange ->
                    exchange.responseHeaders.add("Connection", "close")
                    registryHandler(exchange)
                }

                val transport = JdkHttpTransport.create()
                val client = source.client(destination) { transport(transport) }
                val failure = AtomicReference<Throwable>()
                try {
                    val caller = Thread.ofVirtual().start {
                        try {
                            client.images().copy(source.reference("src:v1"), destination.reference("dst:v1"))
                        } catch (e: Throwable) {
                            failure.set(e)
                        }
                    }
                    withClue("the source blob GET started") { requested.await(20, TimeUnit.SECONDS).shouldBeTrue() }

                    caller.interrupt()

                    withClue("the copy stopped") { caller.join(Duration.ofSeconds(10)).shouldBeTrue() }
                    failure.get().shouldBeInstanceOf<InterruptedException>()

                    // the source now answers the GET the cancelled copy started
                    release.countDown()

                    assertSoftly {
                        withClue("the source saw the late download aborted") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
                        withClue("transport slots still in flight") { transport.load().shouldContainOnly(0) }
                    }
                } finally {
                    release.countDown()
                    client.close()
                    transport.close()
                }
            }
        }
    }
}
