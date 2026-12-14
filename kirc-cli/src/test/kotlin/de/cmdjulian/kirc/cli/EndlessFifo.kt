package de.cmdjulian.kirc.cli

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A named pipe at [path] that delivers [head] and then zeros without end, for a command that should run until it is
 * cancelled. The writer opens the pipe for reading and writing, so it never fails with EPIPE while the command reopens
 * the pipe (e.g. after sniffing magic bytes). [close] stops the writer and drains the pipe until the writer closed it.
 */
internal class EndlessFifo(val path: Path, head: ByteArray = ByteArray(0)) : AutoCloseable {
    private val consumed = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val drainerOpen = CountDownLatch(1)
    private val writer: Thread

    init {
        check(ProcessBuilder("mkfifo", path.toString()).start().waitFor() == 0) { "mkfifo $path failed" }
        writer = Thread.ofVirtual().start {
            FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE).use { pipe ->
                pipe.write(ByteBuffer.wrap(head))
                val chunk = ByteArray(CHUNK)
                var written = 0L
                while (release.count > 0) {
                    written += pipe.write(ByteBuffer.wrap(chunk))
                    if (written >= CONSUMED) consumed.countDown()
                }
                drainerOpen.await()
            }
        }
    }

    /**
     * Waits until the reader took far more than the pipe buffer holds, so it is busy reading the stream.
     *
     * @return `false` if that did not happen within 20 seconds
     */
    fun awaitConsuming(): Boolean = consumed.await(20, TimeUnit.SECONDS)

    override fun close() {
        // the writer may be blocked on a full pipe: drain it until the writer closed its end
        release.countDown()
        Files.newInputStream(path).use { drain ->
            drainerOpen.countDown()
            drain.transferTo(OutputStream.nullOutputStream())
        }
        writer.join()
    }

    companion object {
        /** Whether named pipes are available (not on Windows). */
        val supported: Boolean = File.separatorChar == '/'

        private const val CHUNK = 64 * 1024
        private const val CONSUMED = 4L * 1024 * 1024
    }
}
