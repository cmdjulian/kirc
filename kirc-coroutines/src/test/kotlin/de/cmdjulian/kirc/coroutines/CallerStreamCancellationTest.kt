package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.FilterOutputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * V125: cancelling a call whose caller-supplied stream throws an `IOException` on interrupt (a `PipedOutputStream`
 * throws `InterruptedIOException`, a socket stream `SocketException`) must end as a cancellation, not as a failure
 * that cancels the parent scope.
 */
@Timeout(60)
class CallerStreamCancellationTest {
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

    /** A pipe whose reader never reads: the first write that fills its buffer blocks until interrupted. */
    private class StalledPipe : FilterOutputStream(PipedOutputStream(PipedInputStream(16))) {
        val writing = CountDownLatch(1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            writing.countDown()
            out.write(b, off, len)
        }

        override fun write(b: Int) {
            writing.countDown()
            out.write(b)
        }
    }

    private fun pushImage() {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("l1")))
        registry.put("app", image, "v1")
    }

    @Test
    fun `cancelling an export blocked in a caller stream cancels the job, not its parent`(): Unit = runBlocking {
        pushImage()
        val pipe = StalledPipe()
        val parent = Job()
        val failure = AtomicReference<Throwable?>()
        val scope = CoroutineScope(parent + Dispatchers.Default)
        val job = scope.launch {
            try {
                images.export(registry.reference("app:v1"), pipe as OutputStream)
            } catch (e: Throwable) {
                failure.set(e)
                throw e
            }
        }
        withContext(Dispatchers.IO) { pipe.writing.await(20, TimeUnit.SECONDS) }.shouldBeTrue()

        job.cancel()
        withTimeout(20.seconds) { job.join() }

        job.isCancelled.shouldBeTrue()
        withClue("the call threw ${failure.get()}") {
            failure.get().shouldBeInstanceOf<CancellationException>()
            parent.isActive.shouldBeTrue()
        }
        parent.cancel()
    }

    @Test
    fun `an IOException thrown after the cancel becomes a CancellationException that keeps it as cause`(): Unit = runBlocking {
        val blocked = CountDownLatch(1)
        val thrown = AtomicReference<Throwable?>()
        VirtualThreads("kirc-test").use { threads ->
            val job = launch(Dispatchers.Default) {
                try {
                    threads.onVirtualThread {
                        blocked.countDown()
                        try {
                            CountDownLatch(1).await()
                        } catch (_: InterruptedException) {
                            // what PipedOutputStream does: an IOException, interrupt flag not restored
                            throw InterruptedIOException("interrupted while writing")
                        }
                    }
                } catch (e: Throwable) {
                    thrown.set(e)
                    throw e
                }
            }
            withContext(Dispatchers.IO) { blocked.await(20, TimeUnit.SECONDS) }.shouldBeTrue()

            job.cancel()
            withTimeout(20.seconds) { job.join() }
        }

        thrown.get().shouldBeInstanceOf<CancellationException>().cause.shouldBeInstanceOf<InterruptedIOException>()
    }

    @Test
    fun `an IOException of an active call is not turned into a cancellation`(): Unit = runBlocking {
        val thrown = VirtualThreads("kirc-test").use { threads ->
            runCatching { threads.onVirtualThread { throw InterruptedIOException("failed") } }.exceptionOrNull()
        }

        thrown.shouldBeInstanceOf<InterruptedIOException>()
    }
}
