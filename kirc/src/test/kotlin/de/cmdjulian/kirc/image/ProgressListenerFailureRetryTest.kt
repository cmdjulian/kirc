package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * F65: a [ProgressListener] exception thrown from inside the upload body is reported by the JDK HttpClient as an
 * IOException, retried as a network error, and the retry succeeds, so the push reports success and the listener's
 * exception is lost although [ProgressListener.onProgress] promises that it fails the transfer.
 */
@Timeout(60)
class ProgressListenerFailureRetryTest {
    private val registry = FakeRegistry()

    // default retries (maxAttempts 3), as a consumer gets them
    private val client: RegistryClient = registry.client { maxAttempts(3) }

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    private class ListenerAbort : RuntimeException("listener aborts the transfer")

    @Test
    fun `an exception thrown by the progress listener during an upload fails the push`(@TempDir dir: Path) {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val layout = image.writeLayout(dir)
        val thrown = AtomicInteger()
        // throws once, on the first STARTED event (sent from the first read of an upload body)
        val listener = ProgressListener { event ->
            if (event.kind == ProgressEvent.Kind.STARTED && thrown.compareAndSet(0, 1)) throw ListenerAbort()
        }

        val failure = shouldThrowAny { client.images().push(registry.reference("app:v1"), layout, TransferOption.progress(listener)) }

        thrown.get() shouldBe 1
        failure.shouldBeInstanceOf<ListenerAbort>()
    }
}
