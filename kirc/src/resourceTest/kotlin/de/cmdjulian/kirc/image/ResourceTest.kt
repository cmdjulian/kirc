package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RootFs
import de.cmdjulian.kirc.model.Tag
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.ints.shouldBeZero
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Tag as JUnitTag

/**
 * Bounded resource usage (docs/v2-plan.md, "Resources"): a synthetic image with one 2 GiB and three 256 MiB layers,
 * generated on the fly and never held in memory, is pushed, pulled to an OCI layout and copied registry to registry
 * by a JVM (or native image) with a 48 MiB heap, exported to archives (plain, gzip and zstd) and imported back (layers
 * compressed while uploading, or verified by decompressing them); eight 384 MiB layers transferred at once need no
 * more memory than one but a small allowance per transfer; interrupted transfers (also eight at once) leave no
 * files, file descriptors or threads behind. Run by the Gradle tasks `resourceTest` and `nativeResourceTest`.
 *
 * The registries keep what is pushed in memory (tmpfs), about 25 GiB for all tests at full size. The system property
 * `kirc.resource.divisor` (Gradle `-Pkirc.resource.divisor=4`, used in CI: runners have 16 GiB of RAM) divides every
 * layer size, down to at least [MIN_LAYER]: the largest layer then still has 512 MiB, ten times the heap, so the
 * proof that memory does not depend on the size holds.
 */
@JUnitTag("resource")
@JUnitTag("integration")
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class ResourceTest {
    private val layerSizes = listOf(2L shl 30, 256L shl 20, 256L shl 20, 256L shl 20).map(::scaled)

    @Test
    fun `push, pull and copy an image far larger than the heap`() {
        val image = SyntheticImage(layerSizes, seed = 1)
        println("layers: ${layerSizes.joinToString { "${it shr 20} MiB" }} (${layerSizes.sum() shr 20} MiB, divisor $DIVISOR)")
        bounded { client, layout ->
            val reference = SOURCE.repository("resource").withTag(Tag("v1"))
            val pushed = timed("push") { client.images().push(reference, image) }
            pushed.digest shouldBe image.root.digest
            pushed.transferredBytes shouldBe layerSizes.sum() + image.config.size

            // the download stream verifies every digest; the sizes show the files are complete
            val pulled = timed("pull") { client.images().pull(reference, layout) }
            pulled.digest shouldBe image.root.digest
            image.layers.forEach { layer ->
                Files.size(layout.resolve("blobs/sha256/${layer.digest.hex}")) shouldBe layer.size
            }

            val target = DESTINATION.repository("resource").withTag(Tag("v1"))
            val copied = timed("copy") { client.images().copy(reference, target) }
            copied.transferredBytes shouldBe layerSizes.sum() + image.config.size
            client.images().manifestDigest(target) shouldBe image.root.digest
        }
    }

    /**
     * Archives with uncompressed layers (as kirc exports the synthetic image), in every compression: an uncompressed
     * tar is read at its offsets in parallel (also after spooling an `InputStream`), a compressed one in one more
     * pass; the import compresses the layers while it uploads them. Then an image with zstd layers is exported and
     * imported again, its layers decompressed and hashed for the diff id check. Each step is held to the old
     * generation limit on its own, steps that run aircompressor's zstd encoder or decoder with an allowance for it.
     */
    @Test
    fun `export to archives and import back with a 48 MiB heap`() {
        val image = SyntheticImage(layerSizes, seed = 400)
        println("layers: ${layerSizes.joinToString { "${it shr 20} MiB" }} (divisor $DIVISOR)")
        bounded(OLD_GEN_LIMIT + ZSTD_ALLOWANCE) { client, layout ->
            val reference = SOURCE.repository("resource-archive").withTag(Tag("v1"))
            step("push") { client.images().push(reference, image) }
            val targets = HashMap<Compression, ImageReference>()
            for (compression in Compression.entries) {
                val zstd = compression == Compression.ZSTD
                val file = layout.resolve("image.tar.${compression.name.lowercase()}")
                val exported = step("export $compression", zstd) { client.images().export(reference, file, compression) }
                exported.digest shouldBe image.root.digest
                Files.size(file) shouldBeGreaterThan layerSizes.sum()

                val target =
                    DESTINATION.repository("resource-import-${compression.name.lowercase()}").withTag(Tag("v1")).also {
                        targets[compression] = it
                    }
                val imported = step("import $compression", zstd) {
                    ImageArchive.open(file).use { archive ->
                        archive.compression shouldBe compression
                        client.images().push(target, archive.source(), compression)
                    }
                }
                (val config, val layers) = ImageManifest.parse(client.manifest(target).bytes())
                config.digest shouldBe Digest.of(image.config)
                val mediaType = when (compression) {
                    Compression.NONE -> MediaTypes.OCI_LAYER_TAR
                    Compression.GZIP -> MediaTypes.OCI_LAYER_TAR_GZIP
                    Compression.ZSTD -> MediaTypes.OCI_LAYER_TAR_ZSTD
                }
                layers.map { it.mediaType }.shouldContainOnly(mediaType)
                imported.blobs.filter { it.digest != config.digest }.map { it.digest } shouldContainExactlyInAnyOrder
                    layers.map { it.digest }
                if (compression == Compression.NONE) {
                    // pushed as they are: the same image
                    imported.digest shouldBe image.root.digest
                    val spooled = DESTINATION.repository("resource-import-stream").withTag(Tag("v1"))
                    val spoolsBefore = tempDirectoryEntries().filter { it.startsWith("kirc-archive-") }
                    val streamed = step("import NONE from an input stream") {
                        Files.newInputStream(file).use { input ->
                            ImageArchive.open(input).use { client.images().push(spooled, it.source(), compression) }
                        }
                    }
                    streamed.digest shouldBe image.root.digest
                    withClue("spool files left") {
                        (tempDirectoryEntries().filter { it.startsWith("kirc-archive-") } - spoolsBefore).shouldBeEmpty()
                    }
                }
                Files.delete(file)
            }

            // zstd layers, as the import above pushed them: verified against the diff ids (decompressed) before the push
            val zstdImage = targets.getValue(Compression.ZSTD)
            val file = layout.resolve("zstd-layers.tar")
            val exported = step("export zstd layers") { client.images().export(zstdImage, file) }
            val reimported = step("import zstd layers", zstd = true) {
                ImageArchive.open(file).use {
                    client.images().push(DESTINATION.repository("resource-reimport-zstd").withTag(Tag("v1")), it.source())
                }
            }
            reimported.digest shouldBe exported.digest
            Files.delete(file)
        }
    }

    /**
     * Push and pull of one 384 MiB layer, then of eight at once (parallelism 8, 3 GiB; sizes divided by [DIVISOR]): the old generation's peak may
     * grow by [PER_TRANSFER_ALLOWANCE] per additional transfer at most (buffers, connections), whatever the layers'
     * size.
     */
    @Test
    fun `memory scales with parallel transfers, not size - 8 large layers at once`() {
        println("layers: 1, then 8 of ${scaled(LARGE_LAYER) shr 20} MiB (divisor $DIVISOR)")
        val single = SyntheticImage(listOf(scaled(LARGE_LAYER)), seed = 100)
        val eight = SyntheticImage(List(8) { scaled(LARGE_LAYER) }, seed = 110)
        bounded { client, layout ->
            fun pushAndPull(image: SyntheticImage, name: String): Long = measured("push and pull $name") {
                val reference = PARALLEL.repository("resource-parallel").withTag(Tag(name))
                val pushed = client.images().push(reference, image, TransferOption.parallelism(8))
                pushed.digest shouldBe image.root.digest
                val pulled = client.images().pull(reference, layout.resolve(name), TransferOption.parallelism(8))
                pulled.transferredBytes shouldBe image.layers.sumOf { it.size } + image.config.size
            }

            val one = pushAndPull(single, "one")
            val all = pushAndPull(eight, "eight")

            println("peak old generation: ${one shr 10} KiB for one layer, ${all shr 10} KiB for eight at once")
            withClue("peak of eight parallel transfers vs one") { all shouldBeLessThanOrEqualTo one + 7 * PER_TRANSFER_ALLOWANCE }
        }
    }

    @Test
    fun `cancelled transfers leave no files or threads behind`() {
        val pulledImage = SyntheticImage(List(8) { scaled(128L shl 20) }, seed = 200)
        val pushedImage = SyntheticImage(List(4) { scaled(128L shl 20) }, seed = 300)
        bounded { client, layout ->
            val reference = SOURCE.repository("resource-cancel").withTag(Tag("v1"))
            client.images().push(reference, pulledImage, TransferOption.parallelism(8))

            interruptMidway("pull x8", pulledImage.layers.map { it.digest }) { listener ->
                client.images().pull(reference, layout, TransferOption.parallelism(8), TransferOption.progress(listener))
            }
            Files.walk(layout).use { files ->
                withClue("partial files") { files.filter { it.fileName.toString().endsWith(".part") }.toList().shouldBeEmpty() }
            }

            interruptMidway("push x4", pushedImage.layers.map { it.digest }) { listener ->
                client.images().push(
                    SOURCE.repository("resource-cancel-push").withTag(Tag("v1")),
                    pushedImage,
                    TransferOption.parallelism(4),
                    TransferOption.progress(listener),
                )
            }
        }
    }

    /**
     * Runs [block] with a client and a temporary layout directory (deleted afterwards), then checks the heap peaks,
     * that no temporary files are left and that the platform threads are back to where they were.
     */
    private fun bounded(oldGenLimit: Long = OLD_GEN_LIMIT, block: (RegistryClient, Path) -> Unit) {
        IntegrationRegistries.assumeAvailable()
        val maxHeap = Runtime.getRuntime().maxMemory()
        println("max heap: ${maxHeap shr 20} MiB")
        withClue("run with -Xmx48m") { maxHeap shouldBeLessThanOrEqualTo (64L shl 20) }
        val tempEntries = tempDirectoryEntries()
        val threads = TestThreads.platformThreads()
        val descriptors = openFileDescriptors()
        val layout = Files.createTempDirectory("kirc-resource-")
        resetPeaks()
        try {
            RegistryClient.builder().build().use { client -> block(client, layout) }
        } finally {
            File(layout.toString()).deleteRecursively()
        }

        val peaks = peaks()
        println("peak heap usage per pool: " + peaks.entries.joinToString { "${it.key}=${it.value shr 20} MiB" })
        val oldGen = peaks.filterKeys { isOldGen(it) }
        if (oldGen.isNotEmpty()) {
            // the old generation holds what lives long: with blobs streamed, that is far less than one layer buffer
            withClue("peak old generation") { oldGen.values.sum() shouldBeLessThan oldGenLimit }
        } else {
            // a collector without generations (or other pool names): the heap as a whole
            withClue("peak heap, no old generation pool in ${peaks.keys}") { peaks.values.sum() shouldBeLessThan HEAP_LIMIT }
        }
        Files.exists(layout).shouldBeFalse()
        withClue("temporary files left") { (tempDirectoryEntries() - tempEntries).shouldBeEmpty() }
        TestThreads.awaitEnded(threads)
        if (descriptors != null) {
            // closed connections and files release their descriptors at once; give the JDK's cleaners a moment
            waitUntil({ "open file descriptors back to ${descriptors.size}, new: ${openFileDescriptors().orEmpty() - descriptors}" }) {
                openFileDescriptors()!!.size <= descriptors.size
            }
        }
    }

    /**
     * Measures the old generation's peak (the heap's if there is no old generation pool) while [block] runs; it must
     * also stay below [OLD_GEN_LIMIT].
     */
    private fun measured(name: String, block: () -> Unit): Long {
        resetPeaks()
        timed(name, block)
        val peaks = peaks()
        val oldGen = peaks.filterKeys { isOldGen(it) }
        val peak = if (oldGen.isNotEmpty()) oldGen.values.sum() else peaks.values.sum()
        withClue("peak of $name") { peak shouldBeLessThan (if (oldGen.isNotEmpty()) OLD_GEN_LIMIT else HEAP_LIMIT) }
        return peak
    }

    /**
     * The open file descriptors of this process with what they point to (`/proc/self/fd`, Linux only; `null`
     * elsewhere): files, sockets, pipes and epoll instances of the `HttpClient`s. Devices are left out: the runtime
     * opens `/dev/random` and `/dev/urandom` on first use (e.g. for `UUID`s) and keeps them for the process.
     */
    private fun openFileDescriptors(): Set<String>? {
        val fds = File("/proc/self/fd")
        if (!fds.isDirectory) return null
        return fds.listFiles().orEmpty().mapNotNullTo(HashSet()) { fd ->
            try {
                Files.readSymbolicLink(fd.toPath()).toString().takeUnless { it.startsWith("/dev/") }?.let { "${fd.name} -> $it" }
            } catch (_: IOException) {
                null // closed while listing (e.g. the directory stream itself)
            }
        }
    }

    /**
     * Runs [operation] on a new thread and interrupts it once all [layers] are being transferred at once and 64 MiB
     * were transferred; it must stop promptly with `InterruptedException`, and no transfer thread may outlive it.
     */
    private fun interruptMidway(name: String, layers: List<Digest>, operation: (ProgressListener) -> Unit) {
        val transferred = ConcurrentHashMap<Digest, Long>()
        val listener = ProgressListener { transferred[it.descriptor.digest] = it.bytes }
        val failure = AtomicReference<Throwable>()
        val caller = Thread.ofVirtual().start {
            try {
                operation(listener)
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        waitUntil(
            {
                "$name transferred ${transferred.values.sum()} bytes, ${layers.count { (transferred[it] ?: 0) > 0 }} of ${layers.size} layers"
            },
        ) {
            (layers.all { (transferred[it] ?: 0) > 0 } && transferred.values.sum() >= 64L shl 20) || !caller.isAlive
        }
        caller.interrupt()
        withClue("$name stopped") { caller.join(Duration.ofSeconds(30)).shouldBeTrue() }
        withClue("$name failure") { failure.get().shouldBeInstanceOf<InterruptedException>() }
        // the operation returns only after all of its transfer threads ended
        withClue("$name: transfer threads alive") { Transfers.alive.get().shouldBeZero() }
        println("$name interrupted after ${transferred.values.sum() shr 20} MiB")
    }

    /** The synthetic image, an [ImageSource] generating its layers on every read. */
    private class SyntheticImage(sizes: List<Long>, seed: Long) : ImageSource {
        class Layer(val seed: Long, val size: Long) {
            val digest: Digest = Digest.compute(SyntheticStream(seed, size))

            fun open(): InputStream = SyntheticStream(seed, size)
        }

        val layers = sizes.mapIndexed { i, size -> Layer(seed + i, size) }
        val config: ByteArray =
            ImageConfig(architecture = "amd64", os = "linux", rootfs = RootFs(diffIds = layers.map { it.digest })).encode()
        val manifest: ByteArray = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
            layers.map { Descriptor(MediaTypes.OCI_LAYER_TAR, it.digest, it.size) },
        ).encode()
        val root = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifest), manifest.size.toLong())

        override fun root(): Descriptor = root

        override fun manifest(descriptor: Descriptor): ByteArray = manifest

        override fun blob(descriptor: Descriptor): BlobSource {
            if (descriptor.digest == Digest.of(config)) return BlobSource.of(config)
            val layer = layers.first { it.digest == descriptor.digest }
            return BlobSource.of({ layer.open() }, layer.size, layer.digest)
        }
    }

    /** [size] deterministic pseudo-random bytes of [seed] (xorshift64*, 8 bytes per step), generated while reading. */
    private class SyntheticStream(seed: Long, private val size: Long) : InputStream() {
        private var state = seed * -0x61c8864680b583ebL or 1
        private var position = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= size) return -1
            val count = minOf(len.toLong(), size - position).toInt()
            var i = off
            val end = off + count
            while (i < end) {
                // the byte at stream offset p is byte (p % 8) of word p / 8, so any read size gives the same stream
                val offsetInWord = ((position + (i - off)) and 7).toInt()
                if (offsetInWord == 0) next()
                var word = current ushr (offsetInWord * 8)
                var j = offsetInWord
                while (j < 8 && i < end) {
                    b[i++] = word.toByte()
                    word = word ushr 8
                    j++
                }
            }
            position += count
            return count
        }

        private var current = 0L

        private fun next() {
            state = state xor (state ushr 12)
            state = state xor (state shl 25)
            state = state xor (state ushr 27)
            current = state * 0x2545F4914F6CDD1DL
        }
    }

    /**
     * Runs [block] as a step of its own: the heap peaks are reset before and the old generation's peak is checked
     * after it, against the limit plus [ZSTD_ALLOWANCE] if the step runs the zstd encoder or decoder ([zstd]).
     */
    private fun <T> step(name: String, zstd: Boolean = false, block: () -> T): T {
        resetPeaks()
        val result = timed(name, block)
        val oldGen = peaks().filterKeys { isOldGen(it) }
        if (oldGen.isNotEmpty()) {
            withClue("peak old generation of $name") {
                oldGen.values.sum() shouldBeLessThan (OLD_GEN_LIMIT + if (zstd) ZSTD_ALLOWANCE else 0)
            }
        }
        return result
    }

    private fun <T> timed(name: String, block: () -> T): T {
        val start = System.nanoTime()
        return block().also {
            val oldGen = peaks().filterKeys { pool -> isOldGen(pool) }.values.sum() shr 20
            println("$name: ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)} ms, peak old generation $oldGen MiB")
        }
    }

    private fun heapPools() = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP && it.isValid }

    private fun resetPeaks() = heapPools().forEach { it.resetPeakUsage() }

    private fun peaks(): Map<String, Long> = heapPools().associate { it.name to (it.peakUsage?.used ?: 0) }

    private fun isOldGen(name: String) = listOf("old", "tenured").any { it in name.lowercase() }

    private fun tempDirectoryEntries(): Set<String> = File(System.getProperty("java.io.tmpdir")).list().orEmpty()
        .filter { it.startsWith("kirc") }.toSet()

    private fun waitUntil(what: () -> String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "${what()}: not reached in time" }
            Thread.sleep(100)
        }
    }

    private companion object {
        val SOURCE = Target.REGISTRY2_ANONYMOUS
        val DESTINATION = Target.REGISTRY3_ANONYMOUS

        /** The registry of the parallel test, so the registries' in-memory storage is spread. */
        val PARALLEL = Target.ZOT_ANONYMOUS

        /** What every layer size is divided by (system property `kirc.resource.divisor`, default 1). */
        val DIVISOR: Long = System.getProperty("kirc.resource.divisor")?.toLong()?.also { require(it >= 1) } ?: 1

        /** The smallest layer when sizes are divided: larger than the heap, and the interrupt tests need 64 MiB in flight. */
        const val MIN_LAYER: Long = 64L shl 20

        fun scaled(size: Long): Long = if (DIVISOR == 1L) size else maxOf(size / DIVISOR, MIN_LAYER)

        /** The layer size of the parallel test (before [scaled]). */
        const val LARGE_LAYER: Long = 384L shl 20

        /**
         * How much the old generation's peak may grow per additional parallel transfer: its buffers (64 KiB), the
         * connection's and the pooled `HttpClient`'s buffers, a progress tracker. Far below one layer.
         */
        const val PER_TRANSFER_ALLOWANCE: Long = 1L shl 20

        /** The old generation's peak; a single 2 GiB layer, or even one of 256 MiB, could never fit. */
        const val OLD_GEN_LIMIT: Long = 32L shl 20

        /**
         * Extra old generation for steps that run the zstd encoder or decoder: aircompressor's encoder grows its input
         * buffer to four windows (8 MiB at level 3) in doubling steps, one encoder per layer, and its decoder holds a
         * window (2 MiB) plus a block buffer. Arrays of half a G1 region (512 KiB here) or more are humongous and count
         * as old generation until a collection reclaims them, so the peak includes some of that garbage.
         */
        const val ZSTD_ALLOWANCE: Long = 12L shl 20

        /** The whole heap's peak where there is no old generation pool. */
        const val HEAP_LIMIT: Long = 48L shl 20
    }
}
