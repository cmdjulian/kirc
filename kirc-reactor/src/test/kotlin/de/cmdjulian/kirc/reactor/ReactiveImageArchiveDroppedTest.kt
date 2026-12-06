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
import reactor.core.Disposable
import reactor.core.Scannable
import reactor.core.publisher.Hooks
import reactor.core.publisher.Operators
import reactor.util.context.Context
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * F26/G9/S18: an archive opened for a subscription that is disposed before it was emitted (the cancel lands after the
 * opening call returned, but before the facade claimed emission) is closed, so the spool file of `open(InputStream)` is
 * deleted.
 *
 * The test reaches that window deterministically: an assembly hook wraps the subscribers and disposes the subscription,
 * on the emitting thread, when the opened [ImageArchive] first arrives, before it is forwarded towards the facade.
 */
@Timeout(60)
class ReactiveImageArchiveDroppedTest {
    private val registry = FakeRegistry()
    private val client = registry.client().reactive()
    private val received = CopyOnWriteArrayList<ReactiveImageArchive>()

    @AfterEach
    fun close() {
        Hooks.resetOnEachOperator(HOOK)
        received.forEach { it.close() }
        client.close()
        registry.close()
    }

    @Test
    fun `an archive built as the subscription is disposed is closed and its spool file deleted`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        client.images().export(registry.reference("app:v1"), file).block()
        val spooled = spoolFiles()

        val subscribed = CountDownLatch(1)
        val input = object : FilterInputStream(Files.newInputStream(file)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                subscribed.await()
                return super.read(b, off, len)
            }
        }
        val subscription = AtomicReference<Disposable>()
        val disposedInWindow = CountDownLatch(1)
        val disposing = AtomicBoolean()
        Hooks.onEachOperator(
            HOOK,
            Operators.lift { _: Scannable, actual: CoreSubscriber<in Any> ->
                DisposeBeforeNext(actual) { value ->
                    if (value is ImageArchive && disposing.compareAndSet(false, true)) {
                        subscription.get().dispose()
                        disposedInWindow.countDown()
                    }
                }
            },
        )

        subscription.set(ReactiveImageArchive.open(input).subscribe { received += it })
        subscribed.countDown()

        withClue("the subscription was disposed between opening and emission") {
            disposedInWindow.await(20, TimeUnit.SECONDS).shouldBeTrue()
        }
        received.shouldBeEmpty()
        withClue("the spool file of the archive built for the disposed subscription is deleted") {
            waitUntil { (spoolFiles() - spooled).isEmpty() }
        }
    }

    /** Runs [beforeNext] with a value before forwarding it to [actual]. */
    private class DisposeBeforeNext(private val actual: CoreSubscriber<in Any>, private val beforeNext: (Any) -> Unit) :
        CoreSubscriber<Any> {
        override fun currentContext(): Context = actual.currentContext()

        override fun onSubscribe(s: Subscription) = actual.onSubscribe(s)

        override fun onNext(t: Any) {
            beforeNext(t)
            actual.onNext(t)
        }

        override fun onError(t: Throwable) = actual.onError(t)

        override fun onComplete() = actual.onComplete()
    }

    private companion object {
        const val HOOK = "ReactiveImageArchiveDroppedTest"
    }
}
