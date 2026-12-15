package de.cmdjulian.kirc.cli

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ShutdownCancellationTest {
    @Test
    fun `shutdown hook cancels the running command and waits for its finally blocks to delete temp files`(@TempDir dir: Path): Unit =
        runBlocking {
            val spool = Files.createFile(dir.resolve("kirc-archive-1.tar"))
            val started = CountDownLatch(1)
            val job = launch {
                runInterruptible(Dispatchers.IO) {
                    try {
                        started.countDown()
                        CountDownLatch(1).await() // blocks like a long transfer until interrupted
                    } finally {
                        Files.deleteIfExists(spool)
                    }
                }
            }
            runInterruptible(Dispatchers.IO) { started.await() }

            val hook = cancelOnShutdown(job, gracePeriod = 10.seconds)
            Runtime.getRuntime().removeShutdownHook(hook).shouldBeTrue()
            // what the JVM does on SIGINT/SIGTERM: run the hook on its own thread while main stays in the event loop
            hook.start()
            job.join()
            runInterruptible(Dispatchers.IO) { hook.join() }

            job.isCancelled.shouldBeTrue()
            Files.exists(spool).shouldBeFalse()
        }

    @Test
    fun `cancelAndAwait gives up after the grace period when the command does not finish`(): Unit = runBlocking {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val job = launch {
            try {
                runInterruptible(Dispatchers.IO) {
                    started.countDown()
                    CountDownLatch(1).await()
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) { runInterruptible(Dispatchers.IO) { release.await() } }
                throw e
            }
        }
        runInterruptible(Dispatchers.IO) { started.await() }
        var finished: Boolean? = null
        val waiter = Thread { finished = cancelAndAwait(job, 50.milliseconds) }
        waiter.start()
        runInterruptible(Dispatchers.IO) { waiter.join() }
        finished shouldBe false
        release.countDown()
        job.join()
    }

    @Test
    fun `cancelAndAwait returns immediately for a completed command`(): Unit = runBlocking {
        val job = launch { }
        job.join()
        cancelAndAwait(job, 1.seconds).shouldBeTrue()
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `readingInterruptibly passes the bytes through and ends a read on a stalled source when interrupted`() {
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        // like System.in on a stalled pipe: the read ignores interrupts until the producer goes on
        val source = object : InputStream() {
            private var sent = false

            override fun read(): Int = error("unused")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sent) {
                    sent = true
                    b.fill(7, off, off + 3)
                    return 3
                }
                while (true) {
                    try {
                        release.await()
                        return -1
                    } catch (_: InterruptedException) {
                        // ignored, like a blocked FileInputStream read
                    }
                }
            }

            override fun close() = closed.countDown()
        }
        val stream = readingInterruptibly(source, closeSource = true)
        val result = AtomicReference<Any>()
        val reader = Thread.ofVirtual().start {
            result.set(runCatching { stream.readNBytes(3).toList() to stream.read() }.fold({ it }, { it }))
        }
        try {
            Thread.sleep(200)
            reader.interrupt()
            reader.join(Duration.ofSeconds(5)) shouldBe true
            result.get().shouldBeInstanceOf<InterruptedException>()
            stream.close()
        } finally {
            release.countDown()
            reader.join()
        }
        closed.await(5, TimeUnit.SECONDS).shouldBeTrue()

        val passed = readingInterruptibly("archive bytes".byteInputStream(), closeSource = false)
        String(passed.readAllBytes()) shouldBe "archive bytes"
        passed.read() shouldBe -1
    }
}
