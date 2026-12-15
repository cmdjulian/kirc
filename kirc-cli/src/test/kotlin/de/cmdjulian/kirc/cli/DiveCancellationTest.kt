package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * V58: cancelling `kirc dive` (Ctrl+C, SIGTERM) while it spools a one-pass archive (a pipe, stdin, the `docker save`
 * stream of the daemon) must stop the spooling and delete the partial `kirc-archive-*.tar`.
 */
@Timeout(120)
class DiveCancellationTest {
    @Test
    fun `cancelling dive while it spools a piped archive stops it and deletes the spool file`(@TempDir dir: Path): Unit = runBlocking {
        assumeTrue(EndlessFifo.supported, "needs mkfifo")
        val archive = EndlessFifo(dir.resolve("image.tar"))
        val spools = { Files.list(tempDirectory).use { files -> files.filter(::isArchiveSpool).toList().toSet() } }
        val before = spools()
        val failure = AtomicReference<Throwable?>()
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val job = scope.launch {
            try {
                DiveCommand().parse(listOf("--json", "archive:${archive.path}"))
            } catch (e: Throwable) {
                failure.set(e)
                throw e
            }
        }
        try {
            withContext(Dispatchers.IO) { archive.awaitConsuming() }.shouldBeTrue()

            job.cancel()
            withClue("dive did not stop on cancel") { withTimeout(20.seconds) { job.join() } }

            failure.get().shouldBeInstanceOf<CancellationException>()
            spools() shouldBe before
        } finally {
            withContext(Dispatchers.IO) { archive.close() }
            job.cancelAndJoin()
            scope.cancel()
        }
    }
}

private val tempDirectory: Path = Path.of(System.getProperty("java.io.tmpdir"))

private fun isArchiveSpool(file: Path): Boolean = file.fileName.toString().let { it.startsWith("kirc-archive-") && it.endsWith(".tar") }
