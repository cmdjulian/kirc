package de.cmdjulian.kirc.transport

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import org.junit.jupiter.api.Test

class PendingExchangeTest {
    @Test
    fun `finish consumes watchdog timeout interrupt and returns true`() {
        val pending = PendingExchange(Thread.currentThread(), timeoutNanos = 10L)
        try {
            pending.check(System.nanoTime() + 1_000_000_000L)
            pending.finish().shouldBeTrue()
            Thread.currentThread().isInterrupted.shouldBeFalse()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `finish preserves a real cancel interrupt that arrived before watchdog check`() {
        val pending = PendingExchange(Thread.currentThread(), timeoutNanos = 10L)
        try {
            Thread.currentThread().interrupt()
            pending.check(System.nanoTime() + 1_000_000_000L)
            pending.finish().shouldBeFalse()
            Thread.currentThread().isInterrupted.shouldBeTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `finish returns false when no timeout occurred`() {
        val pending = PendingExchange(Thread.currentThread(), timeoutNanos = 60_000_000_000L)
        pending.touch()
        pending.check(System.nanoTime())
        pending.finish().shouldBeFalse()
    }
}
