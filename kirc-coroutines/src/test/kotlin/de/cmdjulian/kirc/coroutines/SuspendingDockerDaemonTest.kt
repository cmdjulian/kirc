package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.archive.ArchiveBuilder
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.tempFileDirectory
import de.cmdjulian.kirc.waitUntil
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/** Cancellation of the coroutine daemon facade must not leak the spooled `docker save` archive. */
@Timeout(60)
class SuspendingDockerDaemonTest {
    @Test
    fun `a cancellation that discards the opened source deletes its spool file`() {
        val image = ImageBuilder.image(Platform("linux", "amd64"), docker = true)
        val tar = ArchiveBuilder.tar(ArchiveBuilder.legacy(Saved(image, "app:v1")))
        // The caller's coroutine runs on this single thread. A task on it runs only once the coroutine has suspended in
        // withContext; the fake daemon answers only after such a task, so the blocking call can never complete before the
        // caller suspended (which would return the result without a dispatch, and the cancel below would never land).
        // It is named like the test thread: blockingTest counts it as a thread that must not block (like a
        // Dispatchers.Default worker), so a cleanup that blocks it (W75) fails there.
        val callerThread = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("Test worker-daemon-caller").factory())
        val base = callerThread.asCoroutineDispatcher()
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val serverThread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    val input = sock.inputStream.bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    callerThread.submit {}.get(10, TimeUnit.SECONDS)
                    sock.outputStream.apply {
                        write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/x-tar\r\nContent-Length: ${tar.size}\r\n\r\n".encodeToByteArray(),
                        )
                        write(tar)
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        val spooled = spoolFiles()
        val cancelled = AtomicBoolean()
        lateinit var job: Job
        // The caller's dispatcher: the resumption after the blocking call returned is dispatched from the facade's
        // virtual thread. The job is cancelled exactly then, i.e. after DockerDaemon.source() produced the source
        // (a withTimeout or a parent cancel landing at that moment), so withContext discards the returned value.
        val caller = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (Thread.currentThread().isVirtual && cancelled.compareAndSet(false, true)) job.cancel()
                base.dispatch(context, block)
            }
        }
        try {
            SuspendingDockerDaemon.connect("tcp://127.0.0.1:${server.localPort}").use { daemon ->
                runBlocking {
                    job = launch(caller, start = CoroutineStart.LAZY) {
                        daemon.source(ImageReference.parse("app:v1")).close()
                    }
                    job.start()
                    job.join()
                }
            }
            withClue("the cancellation landed after the source was opened") { cancelled.get().shouldBeTrue() }
            withClue("the job was cancelled") { job.isCancelled.shouldBeTrue() }
            // the discarded source is closed (its spool file deleted) on a virtual thread, without waiting
            withClue("spool files left") { waitUntil { (spoolFiles() - spooled).isEmpty() } }
        } finally {
            (spoolFiles() - spooled).forEach { Files.deleteIfExists(tempFileDirectory.resolve(it)) }
            base.close()
            server.close()
            serverThread.interrupt()
        }
    }
}
