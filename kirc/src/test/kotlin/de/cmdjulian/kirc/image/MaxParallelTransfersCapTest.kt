package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** `maxParallelTransfers` is documented as a client-wide cap; an explicit operation parallelism must not exceed it. */
@Timeout(60)
class MaxParallelTransfersCapTest {
    private val registry = FakeRegistry()

    @BeforeEach
    fun fourLayersMeetingAtABarrier() {
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = (1..4).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        // every layer download waits until all four reached the server (or 3 s pass): with the cap of 2 honoured only
        // two are ever in flight together, without it all four meet at the barrier
        val barrier = CountDownLatch(layers.size)
        registry.blobGet = { _, digest, _ ->
            if (digest in layers) {
                barrier.countDown()
                barrier.await(3, TimeUnit.SECONDS)
            }
            false
        }
    }

    @AfterEach
    fun close() = registry.close()

    @Test
    fun `an explicit parallelism does not exceed maxParallelTransfers`(@TempDir dir: Path) {
        registry.client { maxParallelTransfers(2) }.use { client ->
            client.images().pull(registry.reference("app"), dir, TransferOption.parallelism(4))
        }

        withClue("blob downloads in flight at once with maxParallelTransfers = 2") {
            registry.maxBlobGetsInFlight.get() shouldBeLessThanOrEqual 2
        }
    }

    @Test
    fun `an explicit export parallelism does not exceed maxParallelTransfers`(@TempDir dir: Path) {
        registry.client { maxParallelTransfers(2) }.use { client ->
            client.images().export(registry.reference("app"), dir.resolve("app.tar"), TransferOption.parallelism(4))
        }

        withClue("blob downloads in flight at once during export with maxParallelTransfers = 2") {
            registry.maxBlobGetsInFlight.get() shouldBeLessThanOrEqual 2
        }
    }
}
