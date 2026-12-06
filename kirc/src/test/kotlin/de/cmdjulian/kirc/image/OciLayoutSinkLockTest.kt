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
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * F57: the index.json lock of [OciLayoutSink] is keyed by the path's spelling, so a sink for the same directory reached
 * through a symlink takes a different lock and its finish() runs concurrently with another sink's read-modify-write.
 */
class OciLayoutSinkLockTest {
    @Test
    @Timeout(30, unit = TimeUnit.SECONDS)
    fun `sinks of the same directory reached through a symlink share the index lock`(@TempDir tmp: Path) {
        val real = Files.createDirectory(tmp.resolve("layout"))
        val link = Files.createSymbolicLink(tmp.resolve("link"), real)
        Files.isSameFile(real, link) shouldBe true

        val sinkA = OciLayoutSink(real)
        val sinkB = OciLayoutSink(link)

        // Hold sink A's index.json lock, as A's finish() would while it reads and rewrites index.json.
        val lockField = OciLayoutSink::class.java.getDeclaredField("lock").apply { isAccessible = true }
        val lockA = lockField.get(sinkA) as ReentrantLock
        lockA.lock()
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
            lockA.unlock()
        }
        finisher.join()
    }
}
