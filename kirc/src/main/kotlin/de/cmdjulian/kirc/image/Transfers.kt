package de.cmdjulian.kirc.image

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs blob transfers in parallel, structured: every task runs on its own virtual thread, at most `parallelism` at a
 * time, started in list order (the calling thread takes a [Semaphore] permit before it starts the next one, so with
 * a parallelism of 1 the tasks run one after the other in order), and [run] returns only when all of them have ended.
 *
 * The first failure cancels the others (by interrupting them, which aborts their HTTP exchanges; tasks not started yet
 * are skipped) and is thrown once they have all stopped. If the calling thread is interrupted while waiting, all
 * tasks are interrupted and awaited and the `InterruptedException` is thrown.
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
        val started = CopyOnWriteArrayList<Thread>()
        fun cancel() = started.forEach { if (it !== Thread.currentThread()) it.interrupt() }
        try {
            tasks.forEachIndexed { i, task ->
                permits.acquire()
                if (failure.get() != null) {
                    permits.release()
                    return@forEachIndexed
                }
                val thread = Thread.ofVirtual().name("kirc-transfer-$i").unstarted {
                    try {
                        task()
                    } catch (e: Throwable) {
                        if (failure.compareAndSet(null, e)) cancel()
                    } finally {
                        permits.release()
                        alive.decrementAndGet()
                    }
                }
                // registered before it starts, so a task failing right away cancels it too
                started += thread
                alive.incrementAndGet()
                thread.start()
                // a failure that raced with the start: the new thread missed its interrupt
                if (failure.get() != null) cancel()
            }
            started.forEach { it.join() }
        } catch (e: InterruptedException) {
            failure.compareAndSet(null, e)
            cancel()
            joinUninterruptibly(started)
            throw e
        }
        failure.get()?.let { throw it }
    }

    /** Waits for [threads]; the caller was interrupted already and throws `InterruptedException` afterwards. */
    internal fun joinUninterruptibly(threads: List<Thread>) {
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
