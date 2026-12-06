package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.spoolFiles
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import reactor.core.Disposable
import reactor.core.publisher.Hooks
import java.io.FilterInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F26: an archive whose subscription is cancelled after the value left the opening call (e.g. a `timeout` firing just
 * as spooling ends) is dropped by the downstream operator (`Operators.onNextDropped`), not discarded, so nobody closes
 * it and the spool file of `open(InputStream)` stays.
 */
@Timeout(60)
class ReactiveImageArchiveDroppedTest {
    private val registry = FakeRegistry()
    private val client = registry.client().reactive()
    private val dropped = CopyOnWriteArrayList<Any>()

    @AfterEach
    fun close() {
        Hooks.resetOnNextDropped()
        dropped.filterIsInstance<AutoCloseable>().forEach { it.close() }
        client.close()
        registry.close()
    }

    @Test
    fun `an archive opened as the subscription is disposed is closed and its spool file deleted`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        client.images().export(registry.reference("app:v1"), file).block()
        val spooled = spoolFiles()

        val droppedLatch = CountDownLatch(1)
        Hooks.onNextDropped {
            dropped += it
            droppedLatch.countDown()
        }
        val subscribed = CountDownLatch(1)
        val input = object : FilterInputStream(Files.newInputStream(file)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                subscribed.await()
                return super.read(b, off, len)
            }
        }
        val subscription = AtomicReference<Disposable>()
        val received = CopyOnWriteArrayList<ReactiveImageArchive>()

        subscription.set(
            ReactiveImageArchive.open(input)
                // the cancel arrives once the archive is on its way downstream, as a timeout firing at that moment does
                .doOnNext { subscription.get().dispose() }
                .subscribe { received += it },
        )
        subscribed.countDown()

        withClue("the archive was opened and then dropped downstream") { droppedLatch.await(20, TimeUnit.SECONDS).shouldBeTrue() }
        received.shouldBeEmpty()
        withClue("the spool file of the dropped archive is deleted") { (spoolFiles() - spooled).shouldBeEmpty() }
    }
}
