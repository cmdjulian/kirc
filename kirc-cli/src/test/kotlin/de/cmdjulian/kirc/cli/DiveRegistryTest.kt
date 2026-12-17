package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Assumptions.assumeTrue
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
            val dive = DiveCommand { _ ->
                TerminalProgress(enabled = true, out = PrintStream(progress, true, Charsets.UTF_8), frameMillis = 10L)
            }
            shouldThrow<NotFoundException> { dive.parse(listOf("--json", "--insecure", "${registry.authority}/$REPO:1")) }

            val text = progress.toString(Charsets.UTF_8)
            text.indexOf("\u001B[?25l") shouldBeGreaterThan -1
            text.lastIndexOf("\u001B[?25h") shouldBeGreaterThan text.lastIndexOf("\u001B[?25l")
            Thread.getAllStackTraces().keys.filter { it.name == "kirc-progress-spinner" && it.isAlive } shouldBe emptyList()
            // the 404 may come before a layer row is drawn: only the failed step's line is certain, and it names the step
            text.replace(Regex("\u001B\\[[?0-9;]*[A-Za-z]"), "") shouldContain Regex("✘ Pulling (layers|1 layer) \\(")
        }
    }

    @Test
    fun `an explicit platform matched by the index entry is analysed although the config names a less specific one`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            // an arm/v6 index entry whose config has no variant (classic builder images look like this)
            val layer = tar("etc/hostname" to "pi")
            val layerDigest = registry.putBlob(REPO, layer)
            val config = """{"architecture":"arm","os":"linux","rootfs":{"type":"layers","diff_ids":["$layerDigest"]}}"""
                .encodeToByteArray()
            val configDigest = registry.putBlob(REPO, config)
            val manifest = ImageManifest(
                schemaVersion = 2,
                mediaType = MediaTypes.OCI_MANIFEST,
                config = Descriptor(MediaTypes.OCI_CONFIG, configDigest, config.size.toLong()),
                layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR, layerDigest, layer.size.toLong())),
            ).encode()
            val manifestDigest = registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest)
            val armV6 = Platform(os = "linux", architecture = "arm", variant = "v6")
            val index = ImageIndex(
                MediaTypes.OCI_INDEX,
                listOf(Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifest.size.toLong(), platform = armV6)),
            ).encode()
            registry.putManifest(REPO, MediaTypes.OCI_INDEX, index, tag = "1")

            val dive = DiveCommand { TerminalProgress(enabled = false) }
            dive.parse(listOf("--json", "-q", "--insecure", "--platform", "linux/arm/v6", "${registry.authority}/$REPO:1"))
        }
    }

    @Test
    fun `dive --json names the selected platform`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedIndex(REPO, "1", listOf(Platform("linux", "arm", "v6"), Platform("linux", "arm", "v7")))

            val out = ByteArrayOutputStream()
            val prev = System.out
            try {
                System.setOut(PrintStream(out, true, Charsets.UTF_8))
                DiveCommand { TerminalProgress(enabled = false) }
                    .parse(listOf("--json", "-q", "--insecure", "--platform", "linux/arm/v7", "${registry.authority}/$REPO:1"))
            } finally {
                System.setOut(prev)
            }

            val text = out.toString(Charsets.UTF_8)
            text shouldContain "\"os\": \"linux\""
            text shouldContain "\"architecture\": \"arm\""
        }
    }

    @Test
    fun `interactive dive with stdout not a terminal fails before the image is pulled`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            // no image is stored: a pull would fail with 404, so only an up-front terminal check gets the usage error
            val dive = DiveCommand { TerminalProgress(enabled = false) }
            val e = shouldThrow<CliExecutionError> { dive.parse(listOf("-q", "--insecure", "${registry.authority}/$REPO:1")) }

            e.message!! shouldContain "needs a terminal"
            e.statusCode shouldBe 2
        }
    }

    @Test
    fun `without a platform an index lacking the host platform falls back to its first image like the local layouts`(): Unit = runBlocking {
        val nonHost = listOf(Platform(os = "linux", architecture = "s390x"), Platform(os = "linux", architecture = "ppc64le"))
        assumeTrue(nonHost.none { it.architecture == Platform.current().architecture })
        MockRegistry().use { registry ->
            val entries = nonHost.map { platform ->
                val layer = tar("arch.txt" to platform.architecture)
                val layerDigest = registry.putBlob(REPO, layer)
                val config = """{"architecture":"${platform.architecture}","os":"linux",""" +
                    """"rootfs":{"type":"layers","diff_ids":["$layerDigest"]}}"""
                val configBytes = config.encodeToByteArray()
                val configDigest = registry.putBlob(REPO, configBytes)
                val manifest = ImageManifest(
                    schemaVersion = 2,
                    mediaType = MediaTypes.OCI_MANIFEST,
                    config = Descriptor(MediaTypes.OCI_CONFIG, configDigest, configBytes.size.toLong()),
                    layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR, layerDigest, layer.size.toLong())),
                ).encode()
                val manifestDigest = registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest)
                Descriptor(MediaTypes.OCI_MANIFEST, manifestDigest, manifest.size.toLong(), platform = platform)
            }
            registry.putManifest(REPO, MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, entries).encode(), tag = "1")

            val out = ByteArrayOutputStream()
            val stdout = System.out
            System.setOut(PrintStream(out, true, Charsets.UTF_8))
            try {
                val dive = DiveCommand { TerminalProgress(enabled = false) }
                dive.parse(listOf("--json", "-q", "--insecure", "${registry.authority}/$REPO:1"))
            } finally {
                System.setOut(stdout)
            }

            out.toString(Charsets.UTF_8) shouldContain "linux"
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
