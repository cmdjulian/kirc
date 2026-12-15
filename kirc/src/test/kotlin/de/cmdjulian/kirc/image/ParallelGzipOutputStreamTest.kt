package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.image.ParallelGzipOutputStream.Companion.BLOCK_SIZE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

@Timeout(120)
class ParallelGzipOutputStreamTest {
    @Test
    fun `the output depends only on the input, not on the parallelism or how it is written`() {
        val data = sample(5 * BLOCK_SIZE + 12_345)
        val reference = gzip(data, parallelism = 1)
        for (parallelism in listOf(2, 3, 8, 64)) {
            gzip(data, parallelism) shouldBe reference
        }
        // written in odd chunks and byte by byte at the block boundaries
        gzip(data, parallelism = 4, chunk = 7_777) shouldBe reference
        gzip(data, parallelism = 4, chunk = 1) shouldBe reference
        decompress(reference) shouldBe data
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 1000, BLOCK_SIZE - 1, BLOCK_SIZE])
    fun `a single block is exactly what GZIPOutputStream writes at level 6`(size: Int) {
        val data = sample(size)
        gzip(data, parallelism = 4) shouldBe jdkGzip(data)
    }

    @ParameterizedTest
    @ValueSource(ints = [BLOCK_SIZE + 1, 2 * BLOCK_SIZE, 3 * BLOCK_SIZE - 1, 3 * BLOCK_SIZE + 1, 40 * BLOCK_SIZE])
    fun `several blocks decompress to the input`(size: Int) {
        val data = sample(size)
        decompress(gzip(data, parallelism = 3)) shouldBe data
    }

    @Test
    fun `incompressible blocks grow their output buffer`() {
        val data = Random(3).nextBytes(4 * BLOCK_SIZE + 5)
        decompress(gzip(data, parallelism = 2)) shouldBe data
    }

    @Test
    fun `the system gzip accepts the output`(@TempDir dir: Path) {
        val gzip = listOf("/usr/bin/gzip", "/bin/gzip").map(Path::of).firstOrNull(Files::isExecutable)
        assumeTrue(gzip != null, "no gzip binary")
        val file = dir.resolve("data.gz")
        Files.write(file, gzip(sample(9 * BLOCK_SIZE + 99), parallelism = 4))
        val process = ProcessBuilder(gzip.toString(), "-t", file.toString()).redirectErrorStream(true).start()
        val message = process.inputStream.readAllBytes().decodeToString()
        process.waitFor(60, TimeUnit.SECONDS) shouldBe true
        Pair(process.exitValue(), message) shouldBe Pair(0, "")
    }

    @Test
    fun `the compressed size stays within 1 percent of single-threaded gzip`() {
        val data = sample(32 * BLOCK_SIZE)
        val parallel = gzip(data, parallelism = 4).size.toDouble()
        val single = jdkGzip(data).size.toDouble()
        (parallel / single) shouldBeLessThan 1.01
    }

    @Test
    fun `Compression GZIP compresses in parallel`() {
        val output = Compression.GZIP.compress(ByteArrayOutputStream())
        output.shouldBeInstanceOf<ParallelGzipOutputStream>()
        Compression.GZIP.abort(output)
        output.deflaters shouldBe 0
    }

    @Test
    fun `abort stops the blocks in flight, frees every deflater and leaves no thread`() {
        val baseline = TestThreads.platformThreads()
        val stream = ParallelGzipOutputStream(ByteArrayOutputStream(), parallelism = 4)
        stream.write(sample(20 * BLOCK_SIZE))
        stream.abort()

        awaitNoDeflaters(stream)
        TestThreads.awaitEnded(baseline)
        shouldThrow<IOException> { stream.write(1) }
        // aborting again or closing after an abort does nothing more
        stream.abort()
        stream.close()
    }

    @Test
    fun `close writes the trailer once, ends the deflaters and closes the output`() {
        var closes = 0
        val bytes = ByteArrayOutputStream()
        val output = object : OutputStream() {
            override fun write(b: Int) = bytes.write(b)

            override fun write(b: ByteArray, off: Int, len: Int) = bytes.write(b, off, len)

            override fun close() {
                closes++
            }
        }
        val stream = ParallelGzipOutputStream(output, parallelism = 2)
        val data = sample(3 * BLOCK_SIZE)
        stream.write(data)
        stream.flush()
        stream.close()
        stream.close()

        decompress(bytes.toByteArray()) shouldBe data
        closes shouldBe 2
        stream.deflaters shouldBe 0
        shouldThrow<IOException> { stream.write(data) }
        shouldThrow<IOException> { stream.flush() }
    }

    @Test
    fun `an interrupt while waiting for a block aborts and throws InterruptedException`() {
        val baseline = TestThreads.platformThreads()
        val stream = ParallelGzipOutputStream(ByteArrayOutputStream(), parallelism = 1)
        var thrown: Throwable? = null
        val started = CountDownLatch(1)
        val writer = Thread.ofVirtual().start {
            started.countDown()
            Thread.currentThread().interrupt()
            try {
                // the window (2 blocks) fills, so the writer must wait for the oldest block
                repeat(64) { stream.write(sample(BLOCK_SIZE)) }
            } catch (e: Throwable) {
                thrown = e
            }
        }
        started.await()
        writer.join()

        thrown.shouldBeInstanceOf<InterruptedException>()
        awaitNoDeflaters(stream)
        TestThreads.awaitEnded(baseline)
        shouldThrow<IOException> { stream.write(1) }
    }

    @Test
    fun `a failing output aborts the stream`() {
        val output = object : OutputStream() {
            override fun write(b: Int) = throw IOException("disk full")
        }
        val stream = ParallelGzipOutputStream(output, parallelism = 2)
        shouldThrow<IOException> { stream.write(sample(4 * BLOCK_SIZE)) }.message shouldBe "disk full"
        awaitNoDeflaters(stream)
        shouldThrow<IOException> { stream.write(1) }.message shouldBe "gzip stream is aborted"
    }

    @Test
    fun `the window is two blocks per core, bounded by the heap`() {
        fun window(parallelism: Int, heap: Long) = ParallelGzipOutputStream(ByteArrayOutputStream(), parallelism, heap).window
        val big = 4L shl 30
        window(4, big) shouldBe 8
        window(16, big) shouldBe 32
        window(64, big) shouldBe ParallelGzipOutputStream.MAX_WINDOW
        window(16, 48L shl 20) shouldBe 6
        window(16, 4L shl 20) shouldBe ParallelGzipOutputStream.MIN_WINDOW
        window(1, big) shouldBe 2
    }

    @Test
    fun `an invalid parallelism is rejected`() {
        shouldThrow<IllegalArgumentException> { ParallelGzipOutputStream(ByteArrayOutputStream(), parallelism = 0) }
    }

    private fun awaitNoDeflaters(stream: ParallelGzipOutputStream) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (stream.deflaters > 0 && System.nanoTime() < deadline) Thread.sleep(5)
        stream.deflaters shouldBe 0
    }

    private companion object {
        /** Half compressible text, half random bytes, different in every block. */
        fun sample(size: Int): ByteArray {
            val random = Random(size)
            val words = listOf("layer ", "image ", "registry ", "manifest ", "blob ", "digest\n")
            val bytes = ByteArray(size)
            var i = 0
            while (i < size) {
                if ((i / 4096) % 2 == 0) {
                    val word = words[random.nextInt(words.size)].encodeToByteArray()
                    val n = minOf(word.size, size - i)
                    System.arraycopy(word, 0, bytes, i, n)
                    i += n
                } else {
                    bytes[i++] = random.nextInt().toByte()
                }
            }
            return bytes
        }

        fun gzip(data: ByteArray, parallelism: Int, chunk: Int = 64 * 1024): ByteArray {
            val bytes = ByteArrayOutputStream()
            ParallelGzipOutputStream(bytes, parallelism).use { stream ->
                var offset = 0
                while (offset < data.size) {
                    val n = minOf(chunk, data.size - offset)
                    if (n == 1) stream.write(data[offset].toInt()) else stream.write(data, offset, n)
                    offset += n
                }
            }
            return bytes.toByteArray()
        }

        fun jdkGzip(data: ByteArray): ByteArray {
            val bytes = ByteArrayOutputStream()
            object : GZIPOutputStream(bytes, 64 * 1024) {
                init {
                    def.setLevel(Deflater.DEFAULT_COMPRESSION)
                }
            }.use { it.write(data) }
            return bytes.toByteArray()
        }

        fun decompress(data: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(data)).readAllBytes()
    }
}
