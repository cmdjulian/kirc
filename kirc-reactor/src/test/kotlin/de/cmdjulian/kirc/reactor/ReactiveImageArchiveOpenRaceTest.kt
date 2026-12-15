package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.waitUntil
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.reactivestreams.Subscription
import reactor.core.CoreSubscriber
import reactor.core.publisher.Hooks
import reactor.core.publisher.Operators
import reactor.util.context.Context
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * S18: a cancel that lands after the opening call returned (and passed Reactor's cancelled check) but before the facade
 * was created must still close the opened archive, which no subscriber ever receives.
 */
@Timeout(60)
class ReactiveImageArchiveOpenRaceTest {
    private val registry = FakeRegistry()
    private val client = registry.client().reactive()
    private val dropped = CopyOnWriteArrayList<Any>()

    @AfterEach
    fun close() {
        Hooks.resetOnEachOperator(HOOK)
        Hooks.resetOnNextDropped()
        dropped.filterIsInstance<AutoCloseable>().forEach { it.close() }
        client.close()
        registry.close()
    }

    @Test
    fun `an archive whose subscription is disposed between opening and emission is closed`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        client.images().export(registry.reference("app:v1"), file).block()
        val spooled = spoolFiles()
        Hooks.onNextDropped { dropped += it }

        val arrived = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val passed = CountDownLatch(1)
        val held = AtomicBoolean()
        // Holds the opened ImageArchive as it leaves the opening call (after MonoCallable's cancelled check) until the
        // test disposed the subscription, then lets it continue towards the facade.
        Hooks.onEachOperator(
            HOOK,
            Operators.lift<Any, Any> { _, actual ->
                object : CoreSubscriber<Any> {
                    override fun currentContext(): Context = actual.currentContext()

                    override fun onSubscribe(s: Subscription) = actual.onSubscribe(s)

                    override fun onNext(t: Any) {
                        if (t !is ImageArchive || !held.compareAndSet(false, true)) return actual.onNext(t)
                        arrived.countDown()
                        var interrupted = false
                        while (true) {
                            try {
                                disposed.await()
                                break
                            } catch (_: InterruptedException) {
                                interrupted = true
                            }
                        }
                        if (interrupted) Thread.currentThread().interrupt()
                        try {
                            actual.onNext(t)
                        } finally {
                            passed.countDown()
                        }
                    }

                    override fun onError(t: Throwable) = actual.onError(t)

                    override fun onComplete() = actual.onComplete()
                }
            },
        )

        val received = CopyOnWriteArrayList<ReactiveImageArchive>()
        val subscription = ReactiveImageArchive.open(Files.newInputStream(file)).subscribe { received += it }
        arrived.await(20, TimeUnit.SECONDS).shouldBeTrue()
        subscription.dispose()
        disposed.countDown()
        passed.await(20, TimeUnit.SECONDS).shouldBeTrue()

        received.shouldBeEmpty()
        // the facade's close() deletes the spool file on a virtual thread, without waiting
        withClue("the spool file of the archive opened for the disposed subscription is deleted") {
            waitUntil { (spoolFiles() - spooled).isEmpty() }
        }
    }

    private companion object {
        const val HOOK = "s18-hold-opened-archive"
    }
}
