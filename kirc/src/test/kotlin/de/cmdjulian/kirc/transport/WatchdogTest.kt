package de.cmdjulian.kirc.transport

import io.kotest.matchers.booleans.shouldBeTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WatchdogTest {
    @Test
    fun `a check that throws does not stop the watchdog from checking other items`() {
        Watchdog(Duration.ofMillis(5)).use { watchdog ->
            val thrown = CountDownLatch(1)
            val failing = Watched {
                thrown.countDown()
                throw IllegalStateException("body close failed on a broken connection")
            }
            watchdog.register(failing)
            thrown.await(5, TimeUnit.SECONDS).shouldBeTrue()
            watchdog.unregister(failing)

            val checked = CountDownLatch(1)
            watchdog.register { checked.countDown() }

            checked.await(5, TimeUnit.SECONDS).shouldBeTrue()
        }
    }
}
