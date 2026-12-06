package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * F38: cancelling the caller must stop the delivery of queued progress events to a non-suspending lambda, and the
 * cancellation must not wait for the backlog to drain.
 */
@Timeout(60)
class ProgressBacklogCancellationTest {
    private val baseline = TestThreads.platformThreads()
    private val registry = FakeRegistry()
    private val client = registry.client().suspending()
    private val images = client.images()
    private val amd64 = Platform("linux", "amd64")

    @AfterEach
    fun close() {
        client.close()
        registry.close()
        TestThreads.awaitEnded(baseline)
    }

    /** An [ImageSink] into a layout that completes [finished] when the pull calls [ImageSink.finish]. */
    private fun signalling(directory: Path, finished: CompletableDeferred<Unit>) = object : ImageSink {
        private val layout = ImageSink.ociLayout(directory)

        override fun contains(descriptor: Descriptor) = layout.contains(descriptor)

        override fun writeBlob(descriptor: Descriptor, content: InputStream) = layout.writeBlob(descriptor, content)

        override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) = layout.writeManifest(descriptor, bytes)

        override fun finish(reference: ImageReference, root: Descriptor) {
            layout.finish(reference, root)
            finished.complete(Unit)
        }
    }

    @Test
    suspend fun `cancelling the caller stops delivering the queued backlog to a non-suspending lambda`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..20).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val finished = CompletableDeferred<Unit>()
        val inLambda = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val calls = AtomicInteger()
        val callsAfterCancel = AtomicInteger()

        coroutineScope {
            val job = launch(Dispatchers.Default) {
                images.pull(registry.reference("app:v1"), signalling(dir, finished)) {
                    // a non-suspending lambda (think UI render): it never checks for cancellation itself
                    calls.incrementAndGet()
                    if (cancelled.count == 0L) callsAfterCancel.incrementAndGet()
                    inLambda.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
            }
            // the first event is in the lambda and the transfer has finished: every other event is queued
            withContext(Dispatchers.IO) { inLambda.await(20, TimeUnit.SECONDS) }.shouldBeTrue()
            withTimeout(20.seconds) { finished.await() }

            job.cancel()
            cancelled.countDown()
            release.countDown()
            withTimeout(20.seconds) { job.join() }
            job.isCancelled.shouldBeTrue()
        }
        withClue("progress lambda calls after the caller was cancelled (total calls ${calls.get()})") {
            callsAfterCancel.get() shouldBe 0
        }
    }
}
