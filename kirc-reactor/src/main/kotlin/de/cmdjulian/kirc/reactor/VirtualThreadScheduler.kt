package de.cmdjulian.kirc.reactor

import reactor.core.publisher.Mono
import reactor.core.scheduler.Scheduler
import reactor.core.scheduler.Schedulers
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The virtual threads a facade runs the blocking core on: a [Scheduler] on a virtual-thread-per-task executor
 * ([Schedulers.fromExecutorService]), owned by the facade and disposed with it. Never `boundedElastic` or `parallel`,
 * so no platform thread of Reactor blocks on a call.
 */
internal class VirtualThreadScheduler(name: String) : AutoCloseable {
    /** Set on the threads of this scheduler, so [close] knows whether it runs on one of them. */
    private val own = ThreadLocal<Boolean>()

    private val factory = Thread.ofVirtual().name("$name-", 0).factory().let { virtual ->
        ThreadFactory { task ->
            virtual.newThread {
                own.set(true)
                task.run()
            }
        }
    }

    private val executor = Executors.newThreadPerTaskExecutor(factory)

    val scheduler: Scheduler = Schedulers.fromExecutorService(executor, name)

    @Volatile
    private var closed = false

    /**
     * A [Mono] that calls [block] on a new virtual thread for every subscription; `null` completes it empty. Disposing
     * the subscription interrupts the thread, which aborts the HTTP exchange of the core. What the interrupted call
     * throws then is not signalled (nobody listens any more, Reactor would only log it as dropped). After [close] it
     * fails with `IllegalStateException`.
     */
    fun <T : Any> mono(block: () -> T?): Mono<T> = Mono.defer {
        check(!closed) { "the facade is closed" }
        val cancelled = AtomicBoolean()
        // .hide() prevents Reactor from using MonoSubscribeOnCallable, whose setMainFuture() races with fast errors
        // and calls future.cancel(true) from the subscribing thread while onErrorResume is already running.
        Mono.fromCallable {
            try {
                block()
            } catch (e: Throwable) {
                if (cancelled.get()) null else throw e
            }
        }.hide().subscribeOn(scheduler).doOnCancel { cancelled.set(true) }
    }

    /** [mono] for a call without result. */
    fun void(block: () -> Unit): Mono<Void> = mono {
        block()
        null
    }

    /**
     * Rejects new calls and interrupts running ones. Disposing the executor interrupts all of its threads; if this runs
     * on one of them (a cleanup downstream of a call, e.g. in `Mono.usingWhen`), that thread's interrupt is cleared
     * again, so what follows on it is not aborted.
     */
    override fun close() {
        closed = true
        val current = Thread.currentThread()
        val clear = own.get() == true && !current.isInterrupted
        scheduler.dispose()
        executor.shutdownNow()
        if (clear) Thread.interrupted()
    }

    /** Rejects new calls and shuts down the executor gracefully without interrupting the current thread. */
    fun shutdown() {
        closed = true
        executor.shutdown()
    }
}
