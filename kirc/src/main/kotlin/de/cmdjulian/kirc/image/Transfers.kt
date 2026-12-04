package de.cmdjulian.kirc.image

import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs blob transfers in parallel, structured: every task runs on its own virtual thread, at most `parallelism` at a
 * time (a [Semaphore]), and [run] returns only when all of them have ended.
 *
 * The first failure cancels the others (by interrupting them, which aborts their HTTP exchanges) and is thrown once
 * they have all stopped. If the calling thread is interrupted while waiting, all tasks are interrupted and awaited and
 * the `InterruptedException` is thrown.
 */
internal object Transfers {
    /**
     * The number of transfer threads alive. It exists only so tests can check that no transfer thread outlives a
     * call: virtual threads cannot be enumerated (`Thread.getAllStackTraces` omits them), also not under native-image.
     */
    internal val alive = AtomicInteger()

    @Throws(InterruptedException::class)
    fun run(parallelism: Int, tasks: List<() -> Unit>) {
        if (tasks.isEmpty()) return
        val permits = Semaphore(parallelism)
        val failure = AtomicReference<Throwable>()
        val threads = ArrayList<Thread>(tasks.size)
        fun cancel() = threads.forEach { if (it !== Thread.currentThread()) it.interrupt() }
        tasks.forEachIndexed { i, task ->
            threads += Thread.ofVirtual().name("kirc-transfer-$i").unstarted {
                try {
                    permits.acquire()
                    try {
                        if (failure.get() == null) task()
                    } finally {
                        permits.release()
                    }
                } catch (e: Throwable) {
                    if (failure.compareAndSet(null, e)) cancel()
                } finally {
                    alive.decrementAndGet()
                }
            }
        }
        // all threads exist before the first one starts, so a failing task can cancel every other one
        threads.forEach {
            alive.incrementAndGet()
            it.start()
        }
        try {
            threads.forEach { it.join() }
        } catch (e: InterruptedException) {
            failure.compareAndSet(null, e)
            cancel()
            joinUninterruptibly(threads)
            throw e
        }
        failure.get()?.let { throw it }
    }

    /** Waits for [threads]; the caller was interrupted already and throws `InterruptedException` afterwards. */
    private fun joinUninterruptibly(threads: List<Thread>) {
        for (thread in threads) {
            while (true) {
                try {
                    thread.join()
                    break
                } catch (_: InterruptedException) {
                    // keep waiting, the tasks were interrupted and end soon
                }
            }
        }
    }
}
