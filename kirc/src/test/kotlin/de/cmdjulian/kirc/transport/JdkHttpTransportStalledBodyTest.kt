package de.cmdjulian.kirc.transport

import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class JdkHttpTransportStalledBodyTest {
    @Test
    fun `interrupt while the request body source is stalled in read returns promptly`() {
        val server = TestServer.http()
        val transport = JdkHttpTransport.create()
        val serverRelease = CountDownLatch(1)
        server.handler = { exchange ->
            serverRelease.await(30, TimeUnit.SECONDS)
            exchange.respond(200, "late")
        }
        val reading = CountDownLatch(1)
        val unstall = CountDownLatch(1)
        // A source that stalls mid-stream, like a socket or pipe with no data: read() blocks on the HttpClient's
        // executor thread, which nobody interrupts.
        val stalled = RequestBody.stream(1024L, {
            object : InputStream() {
                override fun read(): Int = read(ByteArray(1), 0, 1)

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reading.countDown()
                    unstall.await(30, TimeUnit.SECONDS)
                    return -1
                }
            }
        })
        val failure = AtomicReference<Throwable>()
        val caller = Thread.ofVirtual().start {
            try {
                transport.execute(HttpRequest("PUT", server.uri("/upload"), body = stalled)).close()
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        try {
            withClue("the body read started") { reading.await(20, TimeUnit.SECONDS).shouldBeTrue() }

            caller.interrupt()

            val returned = caller.join(Duration.ofSeconds(2))
            withClue({ "execute returned after the interrupt; caller still at:\n" + caller.stackTrace.joinToString("\n") }) {
                returned.shouldBeTrue()
            }
            failure.get().shouldBeInstanceOf<InterruptedException>()
        } finally {
            unstall.countDown()
            serverRelease.countDown()
            caller.join(Duration.ofSeconds(10))
            transport.close()
            server.close()
        }
    }
}
