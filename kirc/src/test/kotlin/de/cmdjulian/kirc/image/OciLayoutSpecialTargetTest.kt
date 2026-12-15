package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * V135: a target that exists and is no regular file (a pipe, `/dev/stdout`, `/dev/null`) is written directly: a
 * temporary file next to it would be created in `/dev` or `/dev/fd` and then renamed over the pipe or device node.
 */
@Timeout(30, unit = TimeUnit.SECONDS)
class OciLayoutSpecialTargetTest {
    @TempDir
    lateinit var directory: Path

    private fun fifo(): Path {
        assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val fifo = directory.resolve("pipe")
        val mkfifo = runCatching { ProcessBuilder("mkfifo", fifo.toString()).inheritIO().start().waitFor() }.getOrNull()
        assumeTrue(mkfifo == 0, "mkfifo not available")
        return fifo
    }

    /** Reads [fifo] in the background; daemon thread, as opening a pipe blocks until a writer opens it. */
    private fun reader(fifo: Path): CompletableFuture<ByteArray> {
        val result = CompletableFuture<ByteArray>()
        Thread {
            result.complete(runCatching { Files.readAllBytes(fifo) }.getOrElse { ByteArray(0) })
        }.apply { isDaemon = true }.start()
        return result
    }

    @Test
    fun `writing atomically to a named pipe writes into the pipe and keeps it`() {
        val fifo = fifo()
        val read = reader(fifo)

        OciLayout.writeAtomically(fifo) { it.write("hello".encodeToByteArray()) }

        Files.isRegularFile(fifo) shouldBe false
        read.get(10, TimeUnit.SECONDS).decodeToString() shouldBe "hello"
        Files.list(directory).use { it.toList() } shouldBe listOf(fifo)
    }

    @Test
    fun `an export to a named pipe streams the archive into the pipe`() {
        val fifo = fifo()
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val read = reader(fifo)

        ImageOperations.export(image.source(), ImageReference.parse("example.com/app:1"), fifo)

        Files.isRegularFile(fifo) shouldBe false
        val bytes = read.get(10, TimeUnit.SECONDS)
        ImageArchive.open(ByteArrayInputStream(bytes)).use { it.image().source().root().digest shouldBe image.digest }
    }
}
