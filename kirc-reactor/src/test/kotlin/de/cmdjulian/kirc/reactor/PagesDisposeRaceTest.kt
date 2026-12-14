package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.client.Page
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledIfSystemProperty
import org.reactivestreams.Subscription
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Hooks
import reactor.core.scheduler.Schedulers
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * F29: `pages` stores the Disposable of a fetch only after `subscribe()` returned. When the fetch finishes before that
 * (fast registry, requesting thread descheduled), the next page's Disposable is overwritten by the finished one, so
 * cancelling the Flux no longer interrupts the running request of the next page.
 */
@Timeout(60)
class PagesDisposeRaceTest {
    private val hookKey = "pages-dispose-race"

    /**
     * Errors Reactor dropped. The schedule hook below runs page 1's task inline, so its worker is disposed (the Mono
     * completed) before schedule() returns, and the placeholder the hook returns is rejected: an artifact of the
     * simulation (a real executor has the task submitted before it can complete). Anything else must not be dropped.
     */
    private val dropped = CopyOnWriteArrayList<Throwable>()

    @BeforeEach
    fun recordDropped() {
        Hooks.onErrorDropped { dropped += it }
    }

    @AfterEach
    fun reset() {
        Schedulers.resetOnScheduleHook(hookKey)
        Hooks.resetOnErrorDropped()
        withClue("dropped errors other than the rejected placeholder") {
            dropped.filterNot { it is RejectedExecutionException }.shouldBeEmpty()
        }
    }

    // its schedule hook runs the facade's virtual-thread task inline on the test thread, which the BlockHound run treats
// as a thread that must not block
    @Test
    @DisabledIfSystemProperty(named = "kirc.blockhound", matches = "true")
    fun `cancelling tagPages aborts the running fetch of the next page even if the first fetch finished early`() {
        val page2Started = CountDownLatch(1)
        val page2Aborted = CountDownLatch(1)
        TestServer.http().use { server ->
            server.handler = { exchange ->
                val last = exchange.requestURI.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("last=") }?.substringAfter('=')
                if (last == null) {
                    exchange.json(200, """{"tags":["a"]}""", "Link" to "<${exchange.requestURI.rawPath}?n=1&last=a>; rel=\"next\"")
                } else {
                    page2Started.countDown()
                    // a slow page 2 (8 KiB of leading JSON whitespace, one byte per 50 ms, ~7 min): it only ends early
                    // if the client aborts the exchange
                    try {
                        exchange.sendResponseHeaders(200, 8192)
                        repeat(8192) {
                            exchange.responseBody.write(' '.code)
                            exchange.responseBody.flush()
                            Thread.sleep(50)
                        }
                    } catch (e: IOException) {
                        page2Aborted.countDown()
                        throw e
                    }
                }
            }
            val hosts = RegistryHosts.builder().endpoint(server.authority, server.base).build()
            RegistryClient.builder().registryHosts(hosts).build().reactive().use { client ->
                // Simulates the requesting thread being descheduled between scheduling page 1 and storing its
                // Disposable: the first scheduled task (the fetch of page 1) runs to completion before schedule()
                // (and thus subscribe()) returns. Later tasks run normally on the virtual threads.
                val first = AtomicBoolean(true)
                Schedulers.onScheduleHook(hookKey) { task ->
                    if (first.compareAndSet(true, false)) {
                        task.run()
                        Runnable { }
                    } else {
                        task
                    }
                }
                val repository = RepositoryRef(Registry(server.authority), Repository("a/b"))
                val gotFirst = CountDownLatch(1)
                val subscriber = object : BaseSubscriber<Page>() {
                    override fun hookOnSubscribe(subscription: Subscription) = requestUnbounded()

                    override fun hookOnNext(value: Page) {
                        gotFirst.countDown()
                    }
                }
                client.tagPages(repository, 1).subscribe(subscriber)
                withClue("page 1 received") { gotFirst.await(10, TimeUnit.SECONDS).shouldBeTrue() }
                withClue("page 2 requested") { page2Started.await(10, TimeUnit.SECONDS).shouldBeTrue() }

                subscriber.cancel()

                withClue("the registry saw the page-2 exchange aborted after cancel") {
                    page2Aborted.await(10, TimeUnit.SECONDS).shouldBeTrue()
                }
            }
        }
    }
}
