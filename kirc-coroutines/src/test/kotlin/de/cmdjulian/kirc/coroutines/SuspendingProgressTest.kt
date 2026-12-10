package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.dribble
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressEvent.Kind.COMPLETED
import de.cmdjulian.kirc.image.ProgressEvent.Kind.PROGRESS
import de.cmdjulian.kirc.image.ProgressEvent.Kind.STARTED
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.trickle
import de.cmdjulian.kirc.waitUntil
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeSortedWith
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The suspending progress lambda of the coroutine facade: it runs in the caller's context, one event at a time, never
 * slows the transfer (intermediate PROGRESS events are conflated, STARTED and final ones always delivered), and its
 * failure or the caller's cancellation cancels the transfer.
 */
@Timeout(60)
class SuspendingProgressTest {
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

    /** An image of [count] random layers of 2 MiB each: several PROGRESS events per layer. */
    private fun bigImage(count: Int) = ImageBuilder.image(
        amd64,
        layers = (1..count).map { i ->
            val bytes = ByteArray(2 shl 20).also { Random(i.toLong()).nextBytes(it) }
            TestLayer(bytes, Digest.of(bytes), MediaTypes.OCI_LAYER_TAR)
        },
    )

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
    suspend fun `a stalled lambda does not hold up the transfer, events are conflated but complete and ordered`(@TempDir dir: Path) {
        val image = bigImage(4)
        registry.put("app", image, "v1")
        val finished = CompletableDeferred<Unit>()
        val events = ArrayList<ProgressEvent>()

        val result = images.pull(registry.reference("app:v1"), signalling(dir, finished)) { event ->
            // the first event waits until the transfer has finished: if the transfer waited for the lambda, it never
            // would
            if (events.isEmpty()) withTimeout(20.seconds) { finished.await() }
            events += event
        }

        val byBlob = events.groupBy { it.descriptor.digest }
        withClue("every blob's final event was delivered before the result") {
            byBlob.keys shouldContainExactlyInAnyOrder result.blobs.map { it.digest }
            byBlob.values.forAll { it.last().kind shouldBe COMPLETED }
        }
        byBlob.values.forAll { blob ->
            withClue("in order STARTED < PROGRESS* < final: $blob") { blob.shouldBeSortedWith(compareBy { it.kind.ordinal }) }
        }
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }.toSet()
        byBlob.filterKeys { it in layers }.values.forAll { blob ->
            blob.first().kind shouldBe ProgressEvent.Kind.QUEUED
            // a 2 MiB layer sends 4 PROGRESS events: queued behind the stalled lambda, only the latest is kept
            withClue("conflated: $blob") { blob.count { it.kind == PROGRESS } shouldBeLessThanOrEqual 1 }
            blob.lastOrNull { it.kind == PROGRESS }?.bytes?.let { it shouldBe blob.first().total }
        }
    }

    @Test
    suspend fun `the lambda runs on the caller's dispatcher, one event at a time`(@TempDir dir: Path) {
        registry.put("app", bigImage(3), "v1")
        val threads = CopyOnWriteArrayList<String>()
        var running = 0
        var maxRunning = 0
        Executors.newSingleThreadExecutor { Thread(it, "caller-thread") }.asCoroutineDispatcher().use { caller ->
            withContext(caller) {
                images.pull(registry.reference("app:v1"), dir, parallelism = 3) {
                    threads += Thread.currentThread().name
                    maxRunning = maxOf(maxRunning, ++running)
                    delay(5.milliseconds)
                    running--
                }
            }
        }
        // with assertions on, kotlinx.coroutines appends the coroutine to the thread name: "caller-thread @coroutine#4"
        threads.shouldNotBeEmpty().forAll { it.substringBefore(" @") shouldBe "caller-thread" }
        maxRunning shouldBe 1
    }

    @Test
    suspend fun `an exception of the lambda cancels the transfer and is thrown`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..3).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        // the lambda throws on the first STARTED of a layer (so that download is in flight; the config is served normally
        // and may start first), when the other downloads may not have started yet
        val aborted = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layers) trickle(exchange, aborted)
            digest in layers
        }

        val failure = shouldThrow<IllegalStateException> {
            withContext(Dispatchers.Default) {
                images.pull(registry.reference("app:v1"), dir, parallelism = 3) { event ->
                    if (event.kind == STARTED && event.descriptor.digest in layers) throw IllegalStateException("boom")
                }
            }
        }

        failure.message shouldBe "boom"
        withClue("the registry saw the download aborted") {
            withContext(Dispatchers.IO) { aborted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
        }
        waitUntil { registry.blobGetsInFlight.get() == 0 }
    }

    @Test
    suspend fun `a timeout inside the lambda is a failure, not a silent end of the progress`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..2).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        val aborted = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layers) trickle(exchange, aborted)
            digest in layers
        }

        val failure = shouldThrow<IllegalStateException> {
            withContext(Dispatchers.Default) {
                images.pull(registry.reference("app:v1"), dir, parallelism = 2) { event ->
                    if (event.kind == STARTED && event.descriptor.digest in layers) withTimeout(10.milliseconds) { awaitCancellation() }
                }
            }
        }

        // with assertions on, kotlinx.coroutines recovers the stack trace: the thrown exception is a copy, its cause the original
        generateSequence<Throwable>(failure) { it.cause }.any { it is TimeoutCancellationException }.shouldBeTrue()
        withClue("the registry saw the download aborted") {
            withContext(Dispatchers.IO) { aborted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
        }
        waitUntil { registry.blobGetsInFlight.get() == 0 }
    }

    @Test
    suspend fun `cancelling the caller cancels the transfer and the lambda`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..2).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        val aborted = CountDownLatch(layers.size)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layers) trickle(exchange, aborted)
            digest in layers
        }
        val inLambda = CountDownLatch(1)
        val lambdaCancelled = CompletableDeferred<Boolean>()

        coroutineScope {
            val job = launch(Dispatchers.Default) {
                images.pull(registry.reference("app:v1"), dir, parallelism = 2) {
                    inLambda.countDown()
                    try {
                        awaitCancellation()
                    } finally {
                        lambdaCancelled.complete(true)
                    }
                }
            }
            waitUntil { inLambda.count == 0L && registry.blobGetsInFlight.get() == layers.size }
            withTimeout(10.seconds) {
                job.cancel()
                job.join()
            }
            job.isCancelled.shouldBeTrue()
            lambdaCancelled.await().shouldBeTrue()
        }
        withClue("the registry saw the downloads aborted") {
            withContext(Dispatchers.IO) { aborted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
        }
    }

    @Test
    suspend fun `without lambda there is no bridge`() {
        withProgress(null) { it }.shouldBeNull()
    }
}
