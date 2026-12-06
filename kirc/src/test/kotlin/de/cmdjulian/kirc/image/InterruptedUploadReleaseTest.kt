package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * An interrupted upload worker must not send a blocking `DELETE` for its session: the interrupt flag is cleared by
 * the `InterruptedException` that reaches `BlobPusher.release`, so it cancels the session synchronously instead of
 * handing it to `abandoned`, and the interrupted push waits for every `DELETE` to time out.
 */
@Timeout(value = 90, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class InterruptedUploadReleaseTest {
    private val registry = FakeRegistry()
    private val releaseDeletes = CountDownLatch(1)

    @AfterEach
    fun close() {
        releaseDeletes.countDown()
        registry.close()
    }

    @Test
    fun `interrupting a push does not wait for DELETEs to a registry that stopped answering`(@TempDir dir: Path) {
        val layers = (1..3).map { Random.nextBytes(8 * 1024 * 1024).let { r -> TestLayer(r, Digest.of(r), MediaTypes.OCI_LAYER_TAR) } }
        val layout = ImageBuilder.image(Platform("linux", "amd64"), layers = layers).writeLayout(dir)
        val digests = layers.map { Digest.of(it.bytes) }
        val deletes = CopyOnWriteArrayList<String>()
        registry.upload = { id, exchange ->
            when (exchange.requestMethod) {
                "PATCH" -> {
                    // a registry that stopped answering: read slowly, never respond
                    try {
                        val buffer = ByteArray(16 * 1024)
                        while (exchange.requestBody.read(buffer) >= 0) Thread.sleep(5)
                    } catch (_: IOException) {
                        // the client aborted the upload
                    } finally {
                        exchange.close()
                    }
                    true
                }

                "DELETE" -> {
                    deletes += id
                    releaseDeletes.await(60, TimeUnit.SECONDS)
                    exchange.close()
                    true
                }

                else -> false
            }
        }
        val events = CopyOnWriteArrayList<ProgressEvent>()
        val failure = AtomicReference<Throwable>()
        registry.client { responseTimeout(Duration.ofSeconds(30)) }.use { own ->
            val caller = Thread.ofVirtual().start {
                try {
                    own.images().push(
                        registry.reference("app:v1"),
                        layout,
                        TransferOption.parallelism(5),
                        TransferOption.progress { events += it },
                    )
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            TransferTest.waitUntil {
                events.filter { it.kind == ProgressEvent.Kind.STARTED }.map { it.descriptor.digest }.containsAll(digests)
            }

            caller.interrupt()

            val stopped = caller.join(Duration.ofSeconds(5))
            withClue("caller stopped within 5s: $stopped; DELETEs sent synchronously by interrupted workers: $deletes") {
                deletes.shouldBeEmpty()
            }
            withClue("the interrupted push returned promptly") { stopped shouldBe true }
            releaseDeletes.countDown()
            caller.join()
        }
    }
}
