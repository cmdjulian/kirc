package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.transport.HttpExecutorTest.Companion.FAST
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * [HttpExecutor.close] aborts running calls with `IllegalStateException`, never by interrupting the callers' threads:
 * an `InterruptedException` would look like the caller's own cancel (the coroutine facade turns it into a silent
 * `CancellationException`), and an interrupt landing after the call returned would hit unrelated code on that thread.
 * It also ends calls past the header wait (response bodies still being read and retry pauses): the transport belongs
 * to the caller and stays open, so nothing else would end them.
 */
@Timeout(60)
class HttpExecutorCloseTest {
    private val request = HttpRequest("GET", URI("http://registry.test/v2/a/blobs/sha256:1"))

    /** A transport whose exchange blocks until it is interrupted, as the transport contract requires. */
    private class StalledTransport : HttpTransport {
        val entered = CountDownLatch(1)

        override fun execute(request: HttpRequest): HttpResponse {
            entered.countDown()
            CountDownLatch(1).await()
            error("unreachable")
        }

        override fun close() = Unit
    }

    /** A body whose reads block until it is closed, like a stalled connection without a FIN. */
    private class StalledBody : InputStream() {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)

        override fun read(): Int = read(ByteArray(1), 0, 1)

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            reading.countDown()
            closed.await()
            throw IOException("closed")
        }

        override fun close() {
            closed.countDown()
        }
    }

    private class FakeTransport(private val respond: () -> HttpResponse) : HttpTransport {
        val calls = CountDownLatch(1)

        override fun execute(request: HttpRequest): HttpResponse = respond().also { calls.countDown() }

        override fun close() = Unit
    }

    private class Outcome(val result: Result<HttpResponse>, val interruptedAfter: Boolean)

    private class Background(val thread: Thread, val done: CountDownLatch, val failure: AtomicReference<Throwable>)

    private fun runInBackground(block: () -> Unit): Background {
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val thread = Thread.ofVirtual().start {
            try {
                block()
            } catch (e: Throwable) {
                failure.set(e)
            } finally {
                done.countDown()
            }
        }
        return Background(thread, done, failure)
    }

    private fun closeWhileRunning(settings: HttpSettings): Outcome {
        val transport = StalledTransport()
        val executor = HttpExecutor(transport, settings)
        val outcome = AtomicReference<Outcome>()
        val call = Thread.ofVirtual().start {
            val result = runCatching { executor.execute(request) }
            outcome.set(Outcome(result, Thread.currentThread().isInterrupted))
        }
        transport.entered.await(10, TimeUnit.SECONDS).shouldBeTrue()

        executor.close()

        call.join(Duration.ofSeconds(10)).shouldBeTrue()
        return outcome.get()
    }

    private fun Outcome.shouldBeClosedFailure() {
        val error = result.exceptionOrNull()
        error.shouldBeInstanceOf<IllegalStateException>()
        error.message shouldBe "client is closed"
        interruptedAfter.shouldBeFalse()
    }

    @Test
    fun `close fails a call waiting for response headers with IllegalStateException, not an interrupt`() {
        closeWhileRunning(FAST.copy(maxAttempts = 1, responseTimeout = Duration.ofMinutes(5))).shouldBeClosedFailure()
    }

    @Test
    fun `close fails a call without response timeout with IllegalStateException, not an interrupt`() {
        closeWhileRunning(FAST.copy(maxAttempts = 1, idleTimeout = null, responseTimeout = null)).shouldBeClosedFailure()
    }

    @Test
    fun `close aborts a response body read in progress`() {
        val body = StalledBody()
        val transport = FakeTransport { HttpResponse(200, Headers.EMPTY, body) }
        // idle timeout far beyond the test timeout, so only close() can end the read
        val executor = HttpExecutor(transport, FAST.copy(idleTimeout = Duration.ofHours(1)))
        val response = executor.execute(request)

        val call = runInBackground { response.body.readAllBytes() }
        body.reading.await()
        executor.close()

        call.done.await(10, TimeUnit.SECONDS).shouldBeTrue()
        call.failure.get().shouldBeInstanceOf<IllegalStateException>().message shouldContain "closed"
    }

    @Test
    fun `close ends a pause before a retry`() {
        val transport = FakeTransport { HttpResponse(503, Headers.of("Retry-After", "30"), InputStream.nullInputStream()) }
        val executor = HttpExecutor(transport, FAST.copy(maxRetryAfter = Duration.ofSeconds(60)))

        val call = runInBackground { executor.execute(request).close() }
        transport.calls.await()
        // wait until the call is in its retry pause (the header wait is an untimed await)
        while (call.thread.state != Thread.State.TIMED_WAITING) Thread.onSpinWait()
        executor.close()

        call.done.await(10, TimeUnit.SECONDS).shouldBeTrue()
        call.failure.get().shouldBeInstanceOf<IllegalStateException>().message shouldContain "closed"
    }

    @Test
    fun `a response arriving after close is closed and the call fails`() {
        lateinit var executor: HttpExecutor
        val body = StalledBody()
        val transport = FakeTransport {
            executor.close()
            HttpResponse(200, Headers.EMPTY, body)
        }
        executor = HttpExecutor(transport, FAST.copy(responseTimeout = null))

        shouldThrow<IllegalStateException> { executor.execute(request) }
        // the abandoned exchange closes its late response in the background
        body.closed.await(10, TimeUnit.SECONDS).shouldBeTrue()
        Thread.currentThread().isInterrupted.shouldBeFalse()
    }
}
