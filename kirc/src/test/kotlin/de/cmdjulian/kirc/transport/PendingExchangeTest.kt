package de.cmdjulian.kirc.transport

import de.cmdjulian.kirc.RequestTimeoutException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class PendingExchangeTest {
    private val request = HttpRequest("GET", URI("http://registry.test/v2/"))
    private val settings = HttpExecutorTest.FAST.copy(responseTimeout = Duration.ofMillis(200), maxAttempts = 1)

    @Test
    fun `a timeout interrupts the worker and reports true, never the caller`() {
        val pending = PendingExchange(timeoutNanos = 10L) {}

        pending.check(System.nanoTime() + 1_000_000_000L)

        pending.worker.isInterrupted.shouldBeTrue()
        Thread.currentThread().isInterrupted.shouldBeFalse()
        pending.finish().shouldBeTrue()
    }

    @Test
    fun `finish returns false when no timeout occurred, and a later check does nothing`() {
        val pending = PendingExchange(timeoutNanos = 60_000_000_000L) {}
        pending.touch()
        pending.check(System.nanoTime())

        pending.finish().shouldBeFalse()
        pending.check(System.nanoTime() + 120_000_000_000L)
        pending.worker.isInterrupted.shouldBeFalse()
    }

    @Test
    fun `a cancel arriving after the watchdog fired is not swallowed by the timeout`() {
        val watchdogFired = CountDownLatch(1)
        val callerInterrupted = CountDownLatch(1)
        // Blocks until the watchdog interrupts it, then holds the exchange open until the caller has been cancelled:
        // the order that used to lose the cancel (one interrupt flag shared by watchdog and caller).
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                try {
                    Thread.sleep(Duration.ofSeconds(20))
                } catch (e: InterruptedException) {
                    watchdogFired.countDown()
                    callerInterrupted.awaitUninterruptibly()
                    throw e
                }
                error("not interrupted")
            }

            override fun close() = Unit
        }
        val failure = AtomicReference<Throwable>()
        val interruptedAfter = AtomicBoolean()
        HttpExecutor(transport, settings).use { executor ->
            val caller = Thread.ofVirtual().start {
                try {
                    executor.execute(request).close()
                } catch (e: Throwable) {
                    failure.set(e)
                    interruptedAfter.set(Thread.currentThread().isInterrupted)
                }
            }
            watchdogFired.await(10, TimeUnit.SECONDS).shouldBeTrue()
            caller.interrupt()
            callerInterrupted.countDown()
            caller.join(Duration.ofSeconds(10)).shouldBeTrue()
        }

        failure.get().shouldBeInstanceOf<InterruptedException>()
        interruptedAfter.get().shouldBeFalse() // like any InterruptedException: thrown, flag cleared
    }

    @Test
    fun `a response arriving after the caller was cancelled is closed`() {
        val arrive = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                arrive.awaitUninterruptibly() // ignores the abort, like a response already on its way
                val body = object : ByteArrayInputStream(ByteArray(4)) {
                    override fun close() = closed.countDown()
                }
                return HttpResponse(200, Headers.EMPTY, body)
            }

            override fun close() = Unit
        }
        val failure = AtomicReference<Throwable>()
        HttpExecutor(transport, settings.copy(responseTimeout = Duration.ofMinutes(1))).use { executor ->
            val caller = Thread.ofVirtual().start {
                try {
                    executor.execute(request).close()
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            Thread.sleep(100)
            caller.interrupt()
            caller.join(Duration.ofSeconds(10)).shouldBeTrue()
            arrive.countDown()
            closed.await(10, TimeUnit.SECONDS).shouldBeTrue()
        }

        failure.get().shouldBeInstanceOf<InterruptedException>()
    }

    @Test
    fun `a timeout still throws RequestTimeoutException and leaves the caller uninterrupted`() {
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                Thread.sleep(Duration.ofSeconds(20))
                error("not interrupted")
            }

            override fun close() = Unit
        }
        HttpExecutor(transport, settings).use { executor ->
            shouldThrow<RequestTimeoutException> { executor.execute(request) }
            Thread.currentThread().isInterrupted.shouldBeFalse()
        }
    }

    @Test
    fun `a transport failing on the watchdog's interrupt times out with that failure as cause`() {
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                try {
                    Thread.sleep(Duration.ofSeconds(20))
                } catch (e: InterruptedException) {
                    throw IOException("exchange aborted", e)
                }
                error("not interrupted")
            }

            override fun close() = Unit
        }
        HttpExecutor(transport, settings.copy(maxAttempts = 1)).use { executor ->
            val timeout = shouldThrow<RequestTimeoutException> { executor.execute(request) }
            timeout.cause.shouldBeInstanceOf<IOException>().message shouldBe "exchange aborted"
        }
    }

    @Test
    fun `a response that still arrives after the timeout is closed and the call times out`() {
        val closed = CountDownLatch(1)
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                try {
                    Thread.sleep(Duration.ofSeconds(20))
                } catch (_: InterruptedException) {
                    // the response was on its way when the watchdog fired
                }
                val body = object : ByteArrayInputStream(ByteArray(4)) {
                    override fun close() = closed.countDown()
                }
                return HttpResponse(200, Headers.EMPTY, body)
            }

            override fun close() = Unit
        }
        HttpExecutor(transport, settings).use { executor ->
            shouldThrow<RequestTimeoutException> { executor.execute(request) }.cause shouldBe null
            closed.await(10, TimeUnit.SECONDS).shouldBeTrue()
        }
    }

    private fun CountDownLatch.awaitUninterruptibly() {
        var interrupted = false
        while (true) {
            try {
                await()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
