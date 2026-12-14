package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ExportSettings
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.RegistryReader
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.image.TransferOption
import de.cmdjulian.kirc.image.Transfers
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.fileSize

/**
 * Deterministic tests (latches, no sleeps) for parallel blob prefetch during registry-to-archive export.
 */
@Timeout(30)
class ExportPrefetchTest {
    private val amd64 = Platform.parse("linux/amd64")
    private val registry = FakeRegistry()
    private val baseline = TestThreads.platformThreads()

    @BeforeEach
    fun resetThreads() {
        Transfers.alive.set(0)
    }

    @AfterEach
    fun tearDown() {
        registry.close()
        Transfers.alive.get() shouldBe 0
        TestThreads.awaitEnded(baseline)
    }

    @Test
    fun `downloads overlap up to parallelism and archive round-trips`(@TempDir dir: Path) {
        val layers = (1..4).map { sizedLayer("layer-$it", 16 * 1024 + it * 1024) }
        val image = ImageBuilder.image(amd64, layers = layers)
        registry.put("app", image, "v1")

        val layerDigests = layers.map { it.descriptor.digest }.toSet()
        val allThreeStarted = CountDownLatch(1)
        registry.blobGet = { _, digest, _ ->
            if (digest in layerDigests) {
                if (registry.blobGetsInFlight.get() >= 3) {
                    allThreeStarted.countDown()
                }
                allThreeStarted.await(10, TimeUnit.SECONDS)
            }
            false
        }

        val archiveFile = dir.resolve("out.tar")
        registry.client().use { client ->
            val result = client.images().export(
                registry.reference("app:v1"),
                archiveFile,
                TransferOption.parallelism(3),
            )
            result.digest shouldBe image.digest
        }

        registry.maxBlobGetsInFlight.get() shouldBeGreaterThanOrEqual 3
        ImageArchive.open(archiveFile).use { archive ->
            archive.verify()
            archive.repoTags() shouldBe listOf("${registry.registry.value}/app:v1")
        }
    }

    @Test
    fun `largest blob is streamed directly and never spooled`(@TempDir dir: Path) {
        val bigLayer = sizedLayer("big", 128 * 1024)
        val small1 = sizedLayer("small1", 4 * 1024)
        val small2 = sizedLayer("small2", 2 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(small1, bigLayer, small2))
        registry.put("app", image, "v1")

        val spoolDir = dir.resolve("spool").also { Files.createDirectories(it) }
        val bigOnCallerThread = AtomicInteger(0)
        val threadsByDigest = ConcurrentHashMap<Digest, String>()
        val allStarted = CountDownLatch(3)

        registry.client().use { client ->
            val ref = registry.reference("app:v1")
            val root = client.manifest(ref)
            val resolver = Resolver(RegistryReader(client, ref.repositoryRef)).also { it.remember(root) }
            val descriptor = Descriptor(root.mediaType, root.digest, root.size.toLong())
            val exportImage = ExportImage(ref, resolver.graph(descriptor, root, PlatformFilter.current()), resolver)

            ArchiveWriter(
                ExportSettings(),
                parallelism = 3,
                spoolDirectory = spoolDir,
            ).write(ByteArrayOutputStream(), listOf(exportImage)) { img, desc, consumer ->
                threadsByDigest[desc.digest] = Thread.currentThread().name
                if (desc.digest == bigLayer.descriptor.digest && !Thread.currentThread().isVirtual) {
                    bigOnCallerThread.incrementAndGet()
                }
                allStarted.countDown()
                allStarted.await(10, TimeUnit.SECONDS)
                totalSpoolBytes(spoolDir) shouldBeLessThanOrEqual (small1.descriptor.size + small2.descriptor.size)
                client.blob(img.reference.repositoryRef, desc.digest, consumer)
            }
        }

        // Largest blob ran on the caller (non-virtual) thread, while small blobs ran on prefetch virtual threads
        bigOnCallerThread.get() shouldBe 1
        threadsByDigest.getValue(small1.descriptor.digest).startsWith("kirc-export-prefetch-") shouldBe true
        threadsByDigest.getValue(small2.descriptor.digest).startsWith("kirc-export-prefetch-") shouldBe true
        Files.list(spoolDir).use { it.toList().shouldBeEmpty() }
    }

    @Test
    fun `byte budget is respected and oversized blobs stream directly`(@TempDir dir: Path) {
        val huge = sizedLayer("huge", 64 * 1024)
        val medium = sizedLayer("medium", 40 * 1024)
        val small1 = sizedLayer("small1", 8 * 1024)
        val small2 = sizedLayer("small2", 8 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(huge, medium, small1, small2))
        registry.put("app", image, "v1")

        val spoolDir = dir.resolve("spool").also { Files.createDirectories(it) }
        val budget = 20L * 1024 // fits small1 + small2 (~18 KiB), not medium (>40 KiB) or huge (>64 KiB)
        val peakDiskBytes = AtomicLong(0)
        val threadsByDigest = ConcurrentHashMap<Digest, String>()

        registry.client().use { client ->
            val ref = registry.reference("app:v1")
            val root = client.manifest(ref)
            val resolver = Resolver(RegistryReader(client, ref.repositoryRef)).also { it.remember(root) }
            val descriptor = Descriptor(root.mediaType, root.digest, root.size.toLong())
            val exportImage = ExportImage(ref, resolver.graph(descriptor, root, PlatformFilter.current()), resolver)

            ArchiveWriter(
                ExportSettings(),
                parallelism = 3,
                spoolDirectory = spoolDir,
                spoolBudgetBytes = budget,
            ).write(ByteArrayOutputStream(), listOf(exportImage)) { img, desc, consumer ->
                threadsByDigest[desc.digest] = Thread.currentThread().name
                client.blob(img.reference.repositoryRef, desc.digest, consumer)
                peakDiskBytes.accumulateAndGet(totalSpoolBytes(spoolDir), ::maxOf)
            }
        }

        peakDiskBytes.get() shouldBeLessThanOrEqual budget
        // Both huge and medium exceeded the budget, so neither was prefetched on a virtual thread
        threadsByDigest.getValue(huge.descriptor.digest).startsWith("kirc-export-prefetch-") shouldBe false
        threadsByDigest.getValue(medium.descriptor.digest).startsWith("kirc-export-prefetch-") shouldBe false
        Files.list(spoolDir).use { it.toList().shouldBeEmpty() }
    }

    @Test
    fun `parallelism 1 writes no temp files`(@TempDir dir: Path) {
        val layers = (1..3).map { sizedLayer("l$it", 8 * 1024) }
        val image = ImageBuilder.image(amd64, layers = layers)
        registry.put("app", image, "v1")

        val spoolDir = dir.resolve("spool").also { Files.createDirectories(it) }
        val sawAnyTempFile = AtomicBoolean(false)

        registry.client().use { client ->
            val ref = registry.reference("app:v1")
            val root = client.manifest(ref)
            val resolver = Resolver(RegistryReader(client, ref.repositoryRef)).also { it.remember(root) }
            val descriptor = Descriptor(root.mediaType, root.digest, root.size.toLong())
            val exportImage = ExportImage(ref, resolver.graph(descriptor, root, PlatformFilter.current()), resolver)

            ArchiveWriter(
                ExportSettings(),
                parallelism = 1,
                spoolDirectory = spoolDir,
            ).write(ByteArrayOutputStream(), listOf(exportImage)) { img, desc, consumer ->
                if (Files.list(spoolDir).use { it.findFirst().isPresent }) sawAnyTempFile.set(true)
                client.blob(img.reference.repositoryRef, desc.digest, consumer)
            }
        }

        sawAnyTempFile.get() shouldBe false
        Files.list(spoolDir).use { it.toList().shouldBeEmpty() }
    }

    @Test
    fun `failure of one download cancels others and leaves no spool files`(@TempDir dir: Path) {
        val big = sizedLayer("big", 32 * 1024)
        val failing = sizedLayer("failing", 16 * 1024)
        val sibling = sizedLayer("sibling", 8 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(big, failing, sibling))
        registry.put("app", image, "v1")

        val spoolDir = dir.resolve("spool").also { Files.createDirectories(it) }
        val bothOtherStarted = CountDownLatch(2)
        val siblingInterrupted = CountDownLatch(1)

        registry.client().use { client ->
            val ref = registry.reference("app:v1")
            val root = client.manifest(ref)
            val resolver = Resolver(RegistryReader(client, ref.repositoryRef)).also { it.remember(root) }
            val descriptor = Descriptor(root.mediaType, root.digest, root.size.toLong())
            val exportImage = ExportImage(ref, resolver.graph(descriptor, root, PlatformFilter.current()), resolver)

            val thrown = shouldThrow<IOException> {
                ArchiveWriter(
                    ExportSettings(),
                    parallelism = 3,
                    spoolDirectory = spoolDir,
                ).write(ByteArrayOutputStream(), listOf(exportImage)) { img, desc, consumer ->
                    when (desc.digest) {
                        failing.descriptor.digest -> {
                            bothOtherStarted.await(10, TimeUnit.SECONDS)
                            throw IOException("boom from prefetch")
                        }

                        sibling.descriptor.digest -> {
                            bothOtherStarted.countDown()
                            try {
                                CountDownLatch(1).await()
                            } catch (e: InterruptedException) {
                                siblingInterrupted.countDown()
                                throw e
                            }
                        }

                        else -> {
                            bothOtherStarted.countDown()
                            client.blob(img.reference.repositoryRef, desc.digest, consumer)
                        }
                    }
                }
            }
            thrown.message shouldBe "boom from prefetch"
        }

        withClue("sibling prefetch was interrupted") { siblingInterrupted.await(5, TimeUnit.SECONDS) shouldBe true }
        Files.list(spoolDir).use { it.toList().shouldBeEmpty() }
    }

    @Test
    fun `prefetch failure recorded before the direct download starts aborts it without streaming the blob`() {
        val big = sizedLayer("big", 32 * 1024)
        val failing = sizedLayer("failing", 16 * 1024)
        val sibling = sizedLayer("sibling", 8 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(big, failing, sibling))
        registry.put("app", image, "v1")

        val siblingStarted = CountDownLatch(1)
        val siblingInterrupted = CountDownLatch(1)
        val bigDownloads = AtomicInteger(0)

        registry.client().use { client ->
            val ref = registry.reference("app:v1")
            val root = client.manifest(ref)
            val resolver = Resolver(RegistryReader(client, ref.repositoryRef)).also { it.remember(root) }
            val descriptor = Descriptor(root.mediaType, root.digest, root.size.toLong())
            val exportImage = ExportImage(ref, resolver.graph(descriptor, root, PlatformFilter.current()), resolver)
            val tasks = listOf(big, failing, sibling).map { BlobTask("blobs/${it.descriptor.digest.hex}", 0, it.descriptor, exportImage) }

            val prefetcher = BlobPrefetcher(tasks, 3, ProgressListener.NONE, { img, desc, consumer ->
                when (desc.digest) {
                    failing.descriptor.digest -> {
                        siblingStarted.await(10, TimeUnit.SECONDS)
                        throw IOException("boom from prefetch")
                    }

                    sibling.descriptor.digest -> {
                        siblingStarted.countDown()
                        try {
                            CountDownLatch(1).await()
                        } catch (e: InterruptedException) {
                            // the failure is recorded before the other prefetches are interrupted
                            siblingInterrupted.countDown()
                            throw e
                        }
                    }

                    else -> {
                        bigDownloads.incrementAndGet()
                        client.blob(img.reference.repositoryRef, desc.digest, consumer)
                    }
                }
            })

            val thrown = shouldThrow<IOException> {
                prefetcher.run(LongArray(1)) { _, body ->
                    // the writer is still busy writing the tar header (e.g. blocked on a slow pipe) when the
                    // prefetch failure is recorded, so it is not downloading yet and cannot be interrupted
                    siblingInterrupted.await(10, TimeUnit.SECONDS) shouldBe true
                    body(ByteArrayOutputStream())
                }
            }
            thrown.message shouldBe "boom from prefetch"
        }

        withClue("the direct blob must not be downloaded after a recorded failure") { bigDownloads.get() shouldBe 0 }
    }

    @Test
    fun `caller interrupt stops all downloads and leaves no spool files`(@TempDir dir: Path) {
        val layers = (1..3).map { sizedLayer("l$it", 16 * 1024 + it * 1024) }
        val image = ImageBuilder.image(amd64, layers = layers)
        registry.put("app", image, "v1")

        val spoolDir = dir.resolve("spool").also { Files.createDirectories(it) }
        val allThreeInFlight = CountDownLatch(3)
        val interruptedGets = AtomicInteger(0)

        registry.client().use { client ->
            val ref = registry.reference("app:v1")
            val root = client.manifest(ref)
            val resolver = Resolver(RegistryReader(client, ref.repositoryRef)).also { it.remember(root) }
            val descriptor = Descriptor(root.mediaType, root.digest, root.size.toLong())
            val exportImage = ExportImage(ref, resolver.graph(descriptor, root, PlatformFilter.current()), resolver)

            val caller = Thread.currentThread()
            val interrupter = Thread.ofVirtual().start {
                if (allThreeInFlight.await(10, TimeUnit.SECONDS)) {
                    caller.interrupt()
                }
            }
            try {
                shouldThrow<InterruptedException> {
                    ArchiveWriter(
                        ExportSettings(),
                        parallelism = 3,
                        spoolDirectory = spoolDir,
                    ).write(ByteArrayOutputStream(), listOf(exportImage)) { _, _, _ ->
                        allThreeInFlight.countDown()
                        try {
                            CountDownLatch(1).await()
                        } catch (e: InterruptedException) {
                            interruptedGets.incrementAndGet()
                            throw e
                        }
                    }
                }
            } finally {
                Thread.interrupted()
                interrupter.join()
            }
        }

        interruptedGets.get() shouldBe 3
        Files.list(spoolDir).use { it.toList().shouldBeEmpty() }
    }

    @Test
    fun `digest mismatch in prefetched blob fails export and target is untouched`(@TempDir dir: Path) {
        val big = sizedLayer("big", 32 * 1024)
        val corrupt = sizedLayer("corrupt", 8 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(big, corrupt))
        registry.put("app", image, "v1")

        // Corrupt the smaller blob in the registry so the prefetched blob fails verification
        registry.blobs("app")[corrupt.descriptor.digest] = ByteArray(corrupt.bytes.size) { 0x42 }

        val target = dir.resolve("corrupt.tar")
        registry.client().use { client ->
            shouldThrow<DigestMismatchException> {
                client.images().export(
                    registry.reference("app:v1"),
                    target,
                    TransferOption.parallelism(3),
                )
            }
        }
        Files.exists(target) shouldBe false
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ArchiveFormat::class)
    fun `archive round-trips in every format regardless of blob order`(format: ArchiveFormat, @TempDir dir: Path) {
        val l1 = sizedLayer("smallest", 2 * 1024, docker = format == ArchiveFormat.LEGACY)
        val l2 = sizedLayer("middle", 16 * 1024, docker = format == ArchiveFormat.LEGACY)
        val l3 = sizedLayer("largest", 64 * 1024, docker = format == ArchiveFormat.LEGACY)
        val image = ImageBuilder.image(amd64, layers = listOf(l1, l2, l3), docker = format == ArchiveFormat.LEGACY)
        registry.put("app", image, "v1")

        val file = dir.resolve("out-$format.tar")
        registry.client().use { client ->
            val exported = client.images().export(
                registry.reference("app:v1"),
                file,
                format,
                TransferOption.parallelism(3),
            )
            exported.digest shouldBe image.digest

            ImageArchive.open(file).use { archive ->
                archive.format shouldBe format
                archive.verify()
                val pushed = client.images().push(
                    registry.reference("reimported:v1"),
                    archive.source(),
                    Compression.NONE,
                )
                if (format != ArchiveFormat.LEGACY) {
                    pushed.digest shouldBe image.digest
                }
            }
        }
    }

    @Test
    fun `progress events fire for streamed and prefetched blobs and never after return`(@TempDir dir: Path) {
        val l1 = sizedLayer("l1", 32 * 1024)
        val l2 = sizedLayer("l2", 16 * 1024)
        val l3 = sizedLayer("l3", 8 * 1024)
        val image = ImageBuilder.image(amd64, layers = listOf(l1, l2, l3))
        registry.put("app", image, "v1")

        val events = CopyOnWriteArrayList<ProgressEvent>()
        val closed = AtomicBoolean(false)
        val eventAfterReturn = AtomicBoolean(false)
        val listener = ProgressListener { event ->
            if (closed.get()) eventAfterReturn.set(true)
            events += event
        }

        val file = dir.resolve("progress.tar")
        registry.client().use { client ->
            client.images().export(
                registry.reference("app:v1"),
                file,
                TransferOption.parallelism(3),
                TransferOption.progress(listener),
            )
        }
        closed.set(true)

        eventAfterReturn.get() shouldBe false
        val configDigest = ImageManifest.parse(image.manifestBytes()).config.digest
        val completedDigests = events.filter { it.kind == ProgressEvent.Kind.COMPLETED }.map { it.descriptor.digest }
        completedDigests.shouldContainExactlyInAnyOrder(
            l1.descriptor.digest,
            l2.descriptor.digest,
            l3.descriptor.digest,
            configDigest,
        )
    }

    private fun sizedLayer(name: String, size: Int, docker: Boolean = false): TestLayer {
        val mediaType = if (docker) MediaTypes.DOCKER_LAYER_TAR else MediaTypes.OCI_LAYER_TAR
        return ImageBuilder.layer(mapOf("$name.txt" to "a".repeat(size)), mediaType, Compression.NONE)
    }

    @Test
    fun `spool size probe tolerates a spool deleted between listing and sizing`(@TempDir dir: Path) {
        val owned = Files.createDirectory(dir.resolve("kirc-export-1"))
        val kept = Files.write(owned.resolve("kept.blob"), ByteArray(7))
        val appended = Files.write(owned.resolve("appended.blob"), ByteArray(5))

        // simulates the writer appending and deleting a spool right after the probe listed it
        totalSpoolBytes(dir) { if (it == appended) Files.delete(appended) } shouldBe kept.fileSize()
    }

    /**
     * Sums the sizes of the regular files under [dir]. Runs on prefetch threads while the writer appends and deletes
     * completed spools, so an entry that vanishes between the directory listing and its attribute read counts as 0
     * instead of failing the download (`Files.walk` would throw there). [beforeSizing] runs right before each entry's
     * attributes are read (test seam for that window).
     */
    private fun totalSpoolBytes(dir: Path, beforeSizing: (Path) -> Unit = {}): Long = try {
        Files.newDirectoryStream(dir).use { entries ->
            entries.sumOf { entry ->
                beforeSizing(entry)
                val attributes = try {
                    Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    null
                }
                when {
                    attributes == null -> 0L
                    attributes.isDirectory -> totalSpoolBytes(entry, beforeSizing)
                    attributes.isRegularFile -> attributes.size()
                    else -> 0L
                }
            }
        }
    } catch (_: NoSuchFileException) {
        0L
    }
}
