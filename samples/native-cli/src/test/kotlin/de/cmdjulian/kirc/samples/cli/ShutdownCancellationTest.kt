package de.cmdjulian.kirc.samples.cli

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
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
}
