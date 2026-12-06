package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Digest
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class BlobSourceTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `an interrupted thread still reads a file source and stays interrupted`() {
        val content = ByteArray(100_000) { it.toByte() }
        val file = Files.write(dir.resolve("layer.tar"), content)
        val source = BlobSource.of(file)
        var digest: Digest? = null
        var tail: ByteArray? = null
        var failure: Throwable? = null
        var interrupted = false

        // the chunked digest pre-pass runs on the caller thread outside the transport: an interruptible channel would
        // turn an interrupt into a ClosedByInterruptException (an IOException) instead of the transport's
        // InterruptedException
        val reader = Thread.ofVirtual().start {
            Thread.currentThread().interrupt()
            try {
                digest = source.open(0).use { Digest.compute(it) }
                tail = source.open(99_990).use { it.readAllBytes() }
            } catch (e: Throwable) {
                failure = e
            }
            interrupted = Thread.currentThread().isInterrupted
        }
        reader.join()

        failure.shouldBeNull()
        digest shouldBe Digest.of(content)
        tail shouldBe content.copyOfRange(99_990, 100_000)
        interrupted.shouldBeTrue()
    }
}
