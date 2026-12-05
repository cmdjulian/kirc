package de.cmdjulian.kirc.coroutines

import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.Executors

/**
 * The virtual threads a facade runs the blocking core on: a dispatcher on a virtual-thread-per-task executor, owned by
 * the facade and closed with it. Never `Dispatchers.IO` or `Default`, so no platform thread blocks on a call.
 */
internal class VirtualThreads(name: String) : AutoCloseable {
    private val dispatcher: ExecutorCoroutineDispatcher =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("$name-", 0).factory()).asCoroutineDispatcher()

    @Volatile
    private var closed = false

    /**
     * Runs [block] on a new virtual thread and suspends until it returns. Cancelling the calling coroutine interrupts
     * the thread, which aborts the HTTP exchange of the core; the call then throws `CancellationException`. After
     * [close] it throws `IllegalStateException` (not a `CancellationException`, which a coroutine would take for a
     * normal cancellation and swallow).
     */
    suspend fun <T> onVirtualThread(block: () -> T): T {
        check(!closed) { "the facade is closed" }
        return runInterruptible(dispatcher, block)
    }

    /**
     * Rejects new calls with `IllegalStateException`; running ones end with the core (closing it aborts them). A call
     * that races with closing may still be rejected by the executor, which cancels it.
     */
    override fun close() {
        closed = true
        dispatcher.close()
    }
}
