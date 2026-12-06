package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.RegistryReader
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.CountDownLatch

/**
 * A caller interrupt must survive [BlobPrefetcher.run] on its non-interrupt exits: neither the final join of the
 * prefetch threads nor the writer's handling of a prefetcher-sent interrupt may swallow it.
 */
@Timeout(30)
class BlobPrefetcherInterruptTest {
    private val amd64 = Platform.parse("linux/amd64")
    private val registry = FakeRegistry()
    private val baseline = TestThreads.platformThreads()

    @BeforeEach
    fun resetThreads() {
        Transfers.alive.set(0)
    }

    @AfterEach
    fun tearDown() {
        Thread.interrupted()
        registry.close()
        Transfers.alive.get() shouldBe 0
        TestThreads.awaitEnded(baseline)
    }

    @Test
    fun `caller interrupt set when the writer fails survives the join of live prefetch threads`(@TempDir dir: Path) {
        val image = exportImage()
        val big = layerDescriptor("big", 32 * 1024)
        val small = layerDescriptor("small", 8 * 1024)
        val caller = Thread.currentThread()
        val writerFailed = CountDownLatch(1)

        val prefetcher = BlobPrefetcher(
            listOf(BlobTask("big", 0, big, image), BlobTask("small", 0, small, image)),
            parallelism = 2,
            progressListener = ProgressListener { },
            downloader = { _, descriptor, _ ->
                if (descriptor == big) {
                    // Like a FileChannel write failing with ClosedByInterruptException: the flag stays set.
                    caller.interrupt()
                    writerFailed.countDown()
                    throw IOException("closed by interrupt")
                }
                awaitIgnoringInterrupts(writerFailed)
                // Stay alive until the caller blocks joining this thread.
                while (caller.state != Thread.State.WAITING) Thread.onSpinWait()
            },
            spoolDirectory = dir,
        )

        shouldThrow<IOException> {
            prefetcher.run(LongArray(1)) { _, write -> write(OutputStream.nullOutputStream()) }
        }.message shouldBe "closed by interrupt"
        withClue("caller interrupt status is kept") { Thread.interrupted() shouldBe true }
    }

    @Test
    fun `caller interrupt arriving after a recorded prefetch failure is not cleared`(@TempDir dir: Path) {
        val image = exportImage()
        val big = layerDescriptor("big", 32 * 1024)
        val small = layerDescriptor("small", 8 * 1024)
        val prefetchFailing = CountDownLatch(1)

        val prefetcher = BlobPrefetcher(
            listOf(BlobTask("big", 0, big, image), BlobTask("small", 0, small, image)),
            parallelism = 2,
            progressListener = ProgressListener { },
            downloader = { _, descriptor, _ ->
                if (descriptor == small) {
                    prefetchFailing.countDown()
                    throw IOException("boom from prefetch")
                }
                if (Thread.interrupted()) throw InterruptedException()
            },
            spoolDirectory = dir,
        )

        shouldThrow<IOException> {
            prefetcher.run(LongArray(1)) { _, write ->
                // The prefetch failure is recorded before the writer starts downloading, so the prefetcher never
                // interrupts the writer. The interrupt that follows is the caller's own. The writer sees the recorded
                // failure before it downloads anything and rethrows it, but the caller's interrupt must stay set.
                prefetchFailing.await()
                while (Transfers.alive.get() != 0) Thread.onSpinWait()
                Thread.currentThread().interrupt()
                write(OutputStream.nullOutputStream())
            }
        }.message shouldBe "boom from prefetch"
        withClue("caller interrupt status is kept") { Thread.interrupted() shouldBe true }
    }

    private fun exportImage(): ExportImage {
        val image = ImageBuilder.image(amd64, layers = listOf(ImageBuilder.layer("base", Compression.NONE)))
        registry.put("app", image, "v1")
        // The fake downloaders never touch the image, so the client may close right away.
        return registry.client().use { client ->
            val ref = registry.reference("app:v1")
            val root = client.manifest(ref)
            val resolver = Resolver(RegistryReader(client, ref.repositoryRef)).also { it.remember(root) }
            val descriptor = Descriptor(root.mediaType, root.digest, root.size.toLong())
            ExportImage(ref, resolver.graph(descriptor, root, PlatformFilter.current()), resolver)
        }
    }

    private fun layerDescriptor(name: String, size: Int): Descriptor =
        ImageBuilder.layer(mapOf("$name.txt" to "a".repeat(size)), MediaTypes.OCI_LAYER_TAR, Compression.NONE).descriptor

    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        while (true) {
            try {
                latch.await()
                return
            } catch (_: InterruptedException) {
                // keep waiting
            }
        }
    }
}
