package de.cmdjulian.kirc.transport

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Something [Watchdog] checks periodically. */
internal fun interface Watched {
    /** Aborts whatever is watched if it has been idle for too long; [now] is `System.nanoTime()`. */
    fun check(now: Long)
}

/**
 * Aborts stalled exchanges, so a silent connection cannot hang a transfer forever: response bodies whose reads block
 * for too long ([ResponseBodyStream]) and exchanges still waiting for response headers ([PendingExchange]). One
 * virtual thread checks everything registered every [period]; it is started on first use.
 */
internal class Watchdog(private val period: Duration) : AutoCloseable {
    private val watched: MutableSet<Watched> = ConcurrentHashMap.newKeySet()
    private val started = AtomicBoolean()

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var closed = false

    fun register(item: Watched) {
        watched.add(item)
        if (!closed && started.compareAndSet(false, true)) {
            thread = Thread.ofVirtual().name("kirc-watchdog").start(::run)
        }
    }

    fun unregister(item: Watched) {
        watched.remove(item)
    }

    private fun run() {
        while (!closed) {
            try {
                Thread.sleep(period)
            } catch (_: InterruptedException) {
                return
            }
            val now = System.nanoTime()
            watched.forEach {
                try {
                    it.check(now)
                } catch (_: Throwable) {
                    // A failing check must not kill the shared watchdog thread.
                }
            }
        }
    }

    override fun close() {
        closed = true
        thread?.interrupt()
    }

    companion object {
        /** A check period that notices a timeout of [shortest] with at most 25 % delay. */
        fun periodFor(shortest: Duration): Duration = shortest.dividedBy(4).coerceIn(Duration.ofMillis(5), Duration.ofSeconds(1))
    }
}
