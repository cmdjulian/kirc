package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * F57: the index.json lock of [OciLayoutSink] must be keyed by the real directory, so a sink for the same directory
 * reached through a symlink shares the lock with another sink and its finish() cannot run concurrently.
 */
class OciLayoutSinkLockTest {
    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun `sinks of the same directory reached through a symlink share the index lock`(@TempDir tmp: Path) {
        val real = Files.createDirectory(tmp.resolve("layout"))
        val link = Files.createSymbolicLink(tmp.resolve("link"), real)
        Files.isSameFile(real, link) shouldBe true

        val sinkB = OciLayoutSink(link)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = Thread.ofVirtual().start {
            OciLayoutSink.withDirectoryLock(real) {
                entered.countDown()
                release.await()
            }
        }
        entered.await(10, TimeUnit.SECONDS) shouldBe true

        val finisher = try {
            val bytes = "{}".encodeToByteArray()
            val root = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(bytes), bytes.size.toLong())
            val thread = Thread.ofVirtual().start { sinkB.finish(ImageReference.parse("example.com/b:1"), root) }
            // Wait until B either parked on the shared lock (correct) or ran its read-modify-write to completion (bug).
            while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TERMINATED) Thread.onSpinWait()
            // The contract: B must not rewrite index.json while A holds the directory's lock.
            Files.exists(real.resolve(OciLayout.INDEX_FILE)) shouldBe false
            thread
        } finally {
            release.countDown()
            holder.join()
        }
        finisher.join()
    }
}
