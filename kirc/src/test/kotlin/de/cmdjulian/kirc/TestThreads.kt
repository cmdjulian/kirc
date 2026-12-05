package de.cmdjulian.kirc

import java.time.Duration

/**
 * Leak checks for the platform threads kirc starts.
 *
 * kirc runs all of its own work on virtual threads (transfers, watchdog, facades); the only platform threads it causes
 * are the selector threads of the JDK `HttpClient`s in [de.cmdjulian.kirc.transport.JdkHttpTransport]'s pool, named
 * `HttpClient-<n>-SelectorManager`, which must end when the client is closed. Virtual threads cannot be enumerated;
 * transfer threads are counted by `Transfers.alive` instead.
 *
 * The checks compare thread identities, not counts of all platform threads: the JDK and native image start runtime
 * threads lazily on first use and keep them (virtual thread carriers, pollers, the timer of sleeping virtual threads,
 * cleaners), so a count of all threads depends on what ran before and is not kirc's to keep. Those runtime threads are
 * daemons. A new thread that is a `HttpClient` thread or not a daemon (as an executor or timer kirc might start by
 * mistake would be) must end; test infrastructure (JUnit's threads, the `HTTP-Dispatcher` of a mock registry) is left
 * out.
 */
object TestThreads {
    /** The live platform threads, the baseline for [awaitEnded]. */
    fun platformThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filterTo(HashSet()) { it.isAlive && !it.isVirtual }

    /** The live platform threads that kirc's transport started. */
    fun kircPlatformThreads(): Set<Thread> = platformThreads().filterTo(HashSet()) { it.name.startsWith("HttpClient-") }

    /** JUnit's own threads (e.g. the `@Timeout` watcher) and the dispatcher of a test's mock registry (JDK `HttpServer`). */
    private fun isTestInfrastructure(thread: Thread) = thread.name.startsWith("junit-") || thread.name == "HTTP-Dispatcher"

    /**
     * Waits until every platform thread that is not in [baseline] and is a `HttpClient` thread or not a daemon has
     * ended (each is joined, so the wait is deterministic) and fails with their names and stacks if one is still alive
     * after [timeout]. Take [baseline] with [platformThreads].
     */
    fun awaitEnded(baseline: Set<Thread>, timeout: Duration = Duration.ofSeconds(30)) {
        val deadline = System.nanoTime() + timeout.toNanos()
        val watched =
            (platformThreads() - baseline).filter { it.name.startsWith("HttpClient-") || (!it.isDaemon && !isTestInfrastructure(it)) }
        for (thread in watched) {
            thread.join(Duration.ofNanos(maxOf(1, deadline - System.nanoTime())))
        }
        val alive = watched.filter { it.isAlive }
        check(alive.isEmpty()) {
            "platform threads still alive after $timeout: " +
                alive.joinToString { "${it.name} at ${it.stackTrace.take(8).joinToString(" <- ")}" }
        }
    }
}
