package de.cmdjulian.kirc.transport

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * [HttpExecutor.close] aborts running calls with `IllegalStateException`, never by interrupting the callers' threads:
 * an `InterruptedException` would look like the caller's own cancel (the coroutine facade turns it into a silent
 * `CancellationException`), and an interrupt landing after the call returned would hit unrelated code on that thread.
 */
@Timeout(30)
class HttpExecutorCloseTest {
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

    private class Outcome(val result: Result<HttpResponse>, val interruptedAfter: Boolean)

    private fun closeWhileRunning(settings: HttpSettings): Outcome {
        val transport = StalledTransport()
        val executor = HttpExecutor(transport, settings)
        val outcome = AtomicReference<Outcome>()
        val call = Thread.ofVirtual().start {
            val result = runCatching { executor.execute(HttpRequest("GET", URI("http://registry.invalid/v2/"))) }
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
        closeWhileRunning(HttpExecutorTest.FAST.copy(maxAttempts = 1, responseTimeout = Duration.ofMinutes(5)))
            .shouldBeClosedFailure()
    }

    @Test
    fun `close fails a call without response timeout with IllegalStateException, not an interrupt`() {
        closeWhileRunning(HttpExecutorTest.FAST.copy(maxAttempts = 1, idleTimeout = null, responseTimeout = null))
            .shouldBeClosedFailure()
    }
}
