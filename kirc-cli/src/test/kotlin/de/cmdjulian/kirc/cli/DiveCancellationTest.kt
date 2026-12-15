package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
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
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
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

    /** W59: the analysis of an `oci:` layout (also the path of a pulled registry image) stops on cancel. */
    @Test
    fun `cancelling dive while it reads a layer of an oci layout stops the read`(@TempDir dir: Path): Unit = runBlocking {
        assumeTrue(EndlessFifo.supported, "needs mkfifo")
        // a layer whose first entry declares 4 GiB, followed by zeros without end: reading it never finishes by itself
        val header = ByteArray(512).also { TarArchiveEntry("big.bin").apply { size = 4L shl 30 }.writeEntryHeader(it) }
        val layerHex = "ab".repeat(32)
        val blobs = Files.createDirectories(dir.resolve("blobs").resolve("sha256"))
        val layer = EndlessFifo(blobs.resolve(layerHex), header)
        val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":[]}}""".encodeToByteArray()
        val configDigest = Digest.of(config)
        Files.write(blobs.resolve(configDigest.hex), config)
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor(MediaTypes.OCI_CONFIG, configDigest, config.size.toLong()),
            listOf(Descriptor(MediaTypes.OCI_LAYER_TAR, Digest.parse("sha256:$layerHex"), 1L shl 40)),
        ).encode()
        val manifestDigest = Digest.of(manifest)
        Files.write(blobs.resolve(manifestDigest.hex), manifest)
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.writeString(
            dir.resolve("index.json"),
            """{"schemaVersion":2,"manifests":[{"mediaType":"${MediaTypes.OCI_MANIFEST}","digest":"$manifestDigest",""" +
                """"size":${manifest.size}}]}""",
        )
        val failure = AtomicReference<Throwable?>()
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        val job = scope.launch {
            try {
                DiveCommand().parse(listOf("--json", "oci:$dir"))
            } catch (e: Throwable) {
                failure.set(e)
                throw e
            }
        }
        try {
            withContext(Dispatchers.IO) { layer.awaitConsuming() }.shouldBeTrue()

            job.cancel()
            withClue("dive did not stop on cancel") { withTimeout(20.seconds) { job.join() } }

            failure.get().shouldBeInstanceOf<CancellationException>()
        } finally {
            withContext(Dispatchers.IO) { layer.close() }
            job.cancelAndJoin()
            scope.cancel()
        }
    }
}

private val tempDirectory: Path = Path.of(System.getProperty("java.io.tmpdir"))

private fun isArchiveSpool(file: Path): Boolean = file.fileName.toString().let { it.startsWith("kirc-archive-") && it.endsWith(".tar") }
