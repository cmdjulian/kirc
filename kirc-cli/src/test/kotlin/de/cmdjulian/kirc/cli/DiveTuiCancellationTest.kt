package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.terminal.Terminal
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * V37: the interactive dive loop must end on a shutdown (SIGTERM, Ctrl+C) instead of running on until the grace period
 * ran out, and must not draw a frame after the shutdown hook restored the terminal.
 */
@Timeout(60)
class DiveTuiCancellationTest {
    /** Keys from [keys]; [poll] waits briefly like a terminal; after [end] the input ends. */
    private class FakeKeys : DiveTui.KeySource {
        val keys = LinkedBlockingQueue<DiveKey>()
        val polling = CountDownLatch(1)

        @Volatile
        private var ended = false

        fun end() {
            ended = true
        }

        override fun poll(): DiveTui.Polled {
            polling.countDown()
            if (ended) return DiveTui.Polled.Eof
            return keys.poll(10, TimeUnit.MILLISECONDS)?.let(DiveTui.Polled::Key) ?: DiveTui.Polled.Nothing
        }

        override fun size(): Pair<Int, Int> = 120 to 40

        override fun close() = Unit
    }

    private val analysis = buildDiveAnalysis("example/app:1.0", "sha256:root", "amd64", "linux", emptyList())
    private val output = ByteArrayOutputStream()
    private val keys = FakeKeys()
    private val screen = DiveTui.DiveScreen(PrintStream(output, true, Charsets.UTF_8), keys)

    @Test
    fun `cancelling the command ends the dive loop`(): Unit = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val job = scope.launch { DiveTui.explore(DiveState(analysis), keys, screen, Terminal()) }
        try {
            withContext(Dispatchers.IO) { keys.polling.await(20, TimeUnit.SECONDS) }.shouldBeTrue()

            job.cancel()
            withClue("the dive loop did not end on cancel") { withTimeout(20.seconds) { job.join() } }
        } finally {
            keys.end()
            job.join()
            scope.cancel()
        }
    }

    @Test
    fun `the dive loop draws nothing after the shutdown hook restored the terminal and ends`(): Unit = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val job = scope.launch { DiveTui.explore(DiveState(analysis), keys, screen, Terminal()) }
        try {
            withContext(Dispatchers.IO) { keys.polling.await(20, TimeUnit.SECONDS) }.shouldBeTrue()

            screen.restore() // what the shutdown hook does
            val restoredAt = output.size()
            keys.keys.put(DiveKey.Down) // a key that redraws the frame

            withClue("the dive loop did not end after the terminal was restored") { withTimeout(20.seconds) { job.join() } }
            output.size() shouldBe restoredAt
        } finally {
            keys.end()
            job.join()
            scope.cancel()
        }
    }
}
