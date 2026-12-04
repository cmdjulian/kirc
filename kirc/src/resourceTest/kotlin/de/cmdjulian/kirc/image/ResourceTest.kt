package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RootFs
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Bounded resource usage (docs/v2-plan.md, "Resources"): a synthetic image with one 2 GiB and three 256 MiB layers,
 * generated on the fly and never held in memory, is pushed, pulled to an OCI layout and copied registry to registry
 * by a JVM (or native image) with a 48 MiB heap; 8 layers transferred at once stay within the same bound, and
 * interrupted transfers leave no files or threads behind. Run by the Gradle tasks `resourceTest` and `nativeResourceTest`.
 */
@Tag("resource")
@Tag("integration")
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class ResourceTest {
    private val layerSizes = listOf(2L shl 30, 256L shl 20, 256L shl 20, 256L shl 20)

    @Test
    fun `push, pull and copy a 2_75 GiB image with a 48 MiB heap`() {
        val image = SyntheticImage(layerSizes, seed = 1)
        bounded { client, layout ->
            val reference = SOURCE.repository("resource").withTag("v1")
            val pushed = timed("push") { client.images().push(reference, image) }
            assertThat(pushed.digest).isEqualTo(image.root.digest)
            assertThat(pushed.transferredBytes).isEqualTo(layerSizes.sum() + image.config.size)

            // the download stream verifies every digest; the sizes show the files are complete
            val pulled = timed("pull") { client.images().pull(reference, layout) }
            assertThat(pulled.digest).isEqualTo(image.root.digest)
            image.layers.forEach { layer ->
                assertThat(Files.size(layout.resolve("blobs/sha256/${layer.digest.hex}"))).isEqualTo(layer.size)
            }

            val target = DESTINATION.repository("resource").withTag("v1")
            val copied = timed("copy") { client.images().copy(reference, target) }
            assertThat(copied.transferredBytes).isEqualTo(layerSizes.sum() + image.config.size)
            assertThat(client.images().manifestDigest(target)).isEqualTo(image.root.digest)
        }
    }

    @Test
    fun `memory scales with parallel transfers, not size - 8 layers at once`() {
        val sizes = List(8) { 256L shl 20 }
        val image = SyntheticImage(sizes, seed = 100)
        bounded { client, layout ->
            val reference = SOURCE.repository("resource-parallel").withTag("v1")
            val pushed = timed("push x8") { client.images().push(reference, image, PushOptions.builder().parallelism(8).build()) }
            assertThat(pushed.digest).isEqualTo(image.root.digest)
            val pulled = timed("pull x8") { client.images().pull(reference, layout, PullOptions.builder().parallelism(8).build()) }
            assertThat(pulled.transferredBytes).isEqualTo(sizes.sum() + image.config.size)
        }
    }

    @Test
    fun `cancelled transfers leave no files or threads behind`() {
        val pulledImage = SyntheticImage(List(4) { 128L shl 20 }, seed = 200)
        val pushedImage = SyntheticImage(List(4) { 128L shl 20 }, seed = 300)
        bounded { client, layout ->
            val reference = SOURCE.repository("resource-cancel").withTag("v1")
            client.images().push(reference, pulledImage)

            interruptMidway("pull") { listener ->
                client.images().pull(reference, layout, PullOptions.builder().parallelism(4).progress(listener).build())
            }
            Files.walk(layout).use { files -> assertThat(files.filter { it.fileName.toString().endsWith(".part") }.toList()).describedAs("partial files").isEmpty() }

            interruptMidway("push") { listener ->
                client.images().push(SOURCE.repository("resource-cancel-push").withTag("v1"), pushedImage, PushOptions.builder().progress(listener).build())
            }
        }
    }

    /**
     * Runs [block] with a client and a temporary layout directory (deleted afterwards), then checks the heap peaks,
     * that no temporary files are left and that the platform threads are back to where they were.
     */
    private fun bounded(block: (RegistryClient, java.nio.file.Path) -> Unit) {
        IntegrationRegistries.assumeAvailable()
        val maxHeap = Runtime.getRuntime().maxMemory()
        println("max heap: ${maxHeap shr 20} MiB")
        assertThat(maxHeap).describedAs("run with -Xmx48m").isLessThanOrEqualTo(64L shl 20)
        val tempEntries = tempDirectoryEntries()
        val threads = platformThreads()
        val threadNames = platformThreadNames()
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
            assertThat(oldGen.values.sum()).describedAs("peak old generation").isLessThan(OLD_GEN_LIMIT)
        } else {
            // a collector without generations (or other pool names): the heap as a whole
            assertThat(peaks.values.sum()).describedAs("peak heap, no old generation pool in ${peaks.keys}").isLessThan(HEAP_LIMIT)
        }
        assertThat(Files.exists(layout)).isFalse()
        assertThat(tempDirectoryEntries()).describedAs("temporary files left").isSubsetOf(tempEntries)
        waitUntil({ "platform threads back to $threads, new: ${platformThreadNames() - threadNames}" }) { platformThreads() <= threads }
    }

    /** Runs [operation] on a new thread and interrupts it after 64 MiB were transferred; it must stop promptly. */
    private fun interruptMidway(name: String, operation: (ProgressListener) -> Unit) {
        val transferred = java.util.concurrent.ConcurrentHashMap<Digest, Long>()
        val listener = ProgressListener { transferred[it.descriptor.digest] = it.bytes }
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val caller = Thread.ofVirtual().start {
            try {
                operation(listener)
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        waitUntil({ "$name transferred ${transferred.values.sum()} bytes" }) { transferred.values.sum() >= 64L shl 20 || !caller.isAlive }
        caller.interrupt()
        assertThat(caller.join(java.time.Duration.ofSeconds(30))).describedAs("$name stopped").isTrue()
        assertThat(failure.get()).describedAs("$name failure").isInstanceOf(InterruptedException::class.java)
        println("$name interrupted after ${transferred.values.sum() shr 20} MiB")
    }

    /** The synthetic image, an [ImageSource] generating its layers on every read. */
    private class SyntheticImage(sizes: List<Long>, seed: Long) : ImageSource {
        class Layer(val seed: Long, val size: Long) {
            val digest: Digest = Digest.compute(SyntheticStream(seed, size))

            fun open(): InputStream = SyntheticStream(seed, size)
        }

        val layers = sizes.mapIndexed { i, size -> Layer(seed + i, size) }
        val config: ByteArray = ImageConfig(architecture = "amd64", os = "linux", rootfs = RootFs(diffIds = layers.map { it.digest })).encode()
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

    private fun <T> timed(name: String, block: () -> T): T {
        val start = System.nanoTime()
        return block().also { println("$name: ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)} ms") }
    }

    private fun heapPools() = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP && it.isValid }

    private fun resetPeaks() = heapPools().forEach { it.resetPeakUsage() }

    private fun peaks(): Map<String, Long> = heapPools().associate { it.name to (it.peakUsage?.used ?: 0) }

    private fun isOldGen(name: String) = listOf("old", "tenured").any { it in name.lowercase() }

    private fun tempDirectoryEntries(): Set<String> = File(System.getProperty("java.io.tmpdir")).list().orEmpty()
        .filter { it.startsWith("kirc") }.toSet()

    /**
     * Live platform threads, without the virtual thread scheduler's carriers (they come and go with load) and the JDK's
     * timer thread for sleeping virtual threads (started once, on first use).
     */
    private fun platformThreads(): Int = platformThreadNames().size

    private fun platformThreadNames(): List<String> =
        Thread.getAllStackTraces().keys.filter { it.isAlive && !it.isVirtual && it.name !in JDK_THREADS && !it.name.startsWith("ForkJoinPool") }.map { it.name }

    private fun waitUntil(what: () -> String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "${what()}: not reached in time" }
            Thread.sleep(100)
        }
    }

    private companion object {
        val JDK_THREADS = setOf("VirtualThread-unparker")

        val SOURCE = Target.REGISTRY2_ANONYMOUS
        val DESTINATION = Target.REGISTRY3_ANONYMOUS

        /** The old generation's peak; a single 2 GiB layer, or even one of 256 MiB, could never fit. */
        const val OLD_GEN_LIMIT: Long = 32L shl 20

        /** The whole heap's peak where there is no old generation pool. */
        const val HEAP_LIMIT: Long = 48L shl 20
    }
}
