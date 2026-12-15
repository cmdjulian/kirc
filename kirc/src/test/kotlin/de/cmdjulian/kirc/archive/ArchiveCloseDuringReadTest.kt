package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random

/** F63: closing an archive while a blob read is running must not report the archive as corrupt. */
class ArchiveCloseDuringReadTest {
    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `closing the archive during a blob read aborts the read with IllegalStateException, not a corruption report`(
        compression: Compression,
        @TempDir dir: Path,
    ) {
        val random = Random(63)
        val content = buildString { repeat(1 shl 20) { append('a' + random.nextInt(26)) } }
        val layer = ImageBuilder.layer(mapOf("big.txt" to content), MediaTypes.OCI_LAYER_TAR, Compression.NONE)
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer))
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")), compression))
        val archive = ImageArchive.open(path)
        // what verify()/push see: the archive is closed (e.g. SuspendingImageArchive.close()) while the read is in flight
        shouldThrow<IllegalStateException> {
            archive.blob(layer.descriptor.digest) { stream ->
                stream.readNBytes(64 * 1024)
                archive.close()
                stream.readAllBytes()
            }
        }
    }

    /**
     * S15: verify() (and the diff-id check before a push) hashes each layer inside a catch that turns decompressor
     * errors into a corruption report; a concurrent close must still surface as IllegalStateException there.
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(Compression::class)
    fun `closing the archive while verify hashes a layer aborts verify with IllegalStateException, not a corruption report`(
        compression: Compression,
        @TempDir dir: Path,
    ) {
        val random = Random(15)
        val content = buildString { repeat(8 shl 20) { append('a' + random.nextInt(26)) } }
        val layer = ImageBuilder.layer(mapOf("big.txt" to content), MediaTypes.OCI_LAYER_TAR_GZIP, Compression.GZIP)
        val image = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(layer))
        val path = ArchiveBuilder.write(dir, "image.tar", ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(image, "app:v1")), compression))

        // the close has to land while the layer is decompressed and hashed (not while it is opened), so retry until an attempt hits it
        var hit: Throwable? = null
        for (_ in 1..ATTEMPTS) {
            val archive = ImageArchive.open(path)
            val opened = archive.openedBytes
            val started = CountDownLatch(1)
            val closer = thread {
                started.await()
                // verify reads the manifest and config first; the close should land once the layer is opened
                while (archive.openedBytes - opened < layer.descriptor.size) Thread.onSpinWait()
                archive.close()
            }
            val failure = runCatching {
                started.countDown()
                archive.verify()
            }.exceptionOrNull()
            closer.join()
            if (failure != null && failure.chain().any { it is IllegalStateException && it.fromLayerStream() }) {
                hit = failure
                break
            }
        }
        withClue("no attempt closed the archive while verify was reading the layer") { hit.shouldNotBeNull() }
        hit.shouldBeInstanceOf<IllegalStateException>()
    }

    private fun Throwable.chain(): Sequence<Throwable> = generateSequence(this) { it.cause }

    /** Thrown by a read of the opened layer stream (decompressing and hashing it), not by opening it. */
    private fun Throwable.fromLayerStream(): Boolean =
        stackTrace.any { it.methodName == "read" && it.className.endsWith("\$ChannelStream") }

    private companion object {
        const val ATTEMPTS = 20
    }
}
