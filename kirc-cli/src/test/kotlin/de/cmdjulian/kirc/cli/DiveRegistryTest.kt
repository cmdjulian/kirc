package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/** `kirc dive` of registry images, against [MockRegistry]. */
class DiveRegistryTest {
    @Test
    fun `a failed pull stops the progress spinner and shows the cursor again`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":[]}}""".encodeToByteArray()
            val configDigest = registry.putBlob(REPO, config)
            // the layer blob is never stored, so its download fails with 404
            val missingLayer = tar("hello.txt" to "hi")
            val manifest = ImageManifest(
                schemaVersion = 2,
                mediaType = MediaTypes.OCI_MANIFEST,
                config = Descriptor(MediaTypes.OCI_CONFIG, configDigest, config.size.toLong()),
                layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR, Digest.of(missingLayer), missingLayer.size.toLong())),
            ).encode()
            registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest, tag = "1")

            val progress = ByteArrayOutputStream()
            val dive = DiveCommand { quiet ->
                ProgressRenderer(quiet, console = true, out = PrintStream(progress, true, Charsets.UTF_8), spinnerIntervalMs = 10L)
            }
            shouldThrow<NotFoundException> { dive.parse(listOf("--ci", "--insecure", "${registry.authority}/$REPO:1")) }

            val text = progress.toString(Charsets.UTF_8)
            text.indexOf("\u001B[?25l") shouldBeGreaterThan -1
            text.lastIndexOf("\u001B[?25h") shouldBeGreaterThan text.lastIndexOf("\u001B[?25l")
            Thread.getAllStackTraces().keys.filter { it.name == "kirc-progress-spinner" && it.isAlive } shouldBe emptyList()
            text shouldContain "Waiting"
        }
    }

    private fun tar(vararg files: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        TarArchiveOutputStream(out).use { tar ->
            for ((name, content) in files) {
                val payload = content.encodeToByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).also { it.size = payload.size.toLong() })
                tar.write(payload)
                tar.closeArchiveEntry()
            }
        }
    }.toByteArray()

    private companion object {
        const val REPO = "dive/app"
    }
}
