package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.image.ImageSource
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Non-distributable (foreign) layers are never downloaded; dive lists them as such and analyses the other layers. */
class DiveForeignLayerTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `an OCI layout without the blob of a foreign layer is analysed with the layer shown as not downloaded`() {
        writeLayoutWithForeignBaseLayer()

        val analysis = runBlocking { analyzeOciLayout("oci:$dir", dir, null, null, 1) }

        assertForeignLayerShown(analysis)
    }

    @Test
    fun `an image source with a foreign layer shows it as not downloaded`() {
        writeLayoutWithForeignBaseLayer()

        val analysis = runBlocking { analyzeImageSource("oci:$dir", ImageSource.ociLayout(dir), null, null, 1) }

        assertForeignLayerShown(analysis)
    }

    private fun assertForeignLayerShown(analysis: DiveAnalysis) {
        analysis.layers.map { it.command } shouldBe listOf("(foreign layer, not downloaded)", "COPY app.txt /")
        analysis.layers[0].addedCount shouldBe 0
        analysis.layers[1].addedCount shouldBe 1
    }

    /** A Windows-style image: a foreign base layer (its blob is not in the layout) and one regular layer. */
    private fun writeLayoutWithForeignBaseLayer() {
        val foreign = "sha256:" + "f".repeat(64)
        val layer = ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out).use { tar ->
                val payload = "app".encodeToByteArray()
                tar.putArchiveEntry(TarArchiveEntry("app.txt").also { it.size = payload.size.toLong() })
                tar.write(payload)
                tar.closeArchiveEntry()
            }
        }.toByteArray()
        val layerDigest = blob(layer)
        val config = """{"architecture":"amd64","os":"windows","rootfs":{"type":"layers","diff_ids":["$foreign","$layerDigest"]},""" +
            """"history":[{"created_by":"Apply image 10.0.17763.1"},{"created_by":"COPY app.txt /"}]}"""
        val configBytes = config.encodeToByteArray()
        val manifest = """{"schemaVersion":2,"mediaType":"application/vnd.docker.distribution.manifest.v2+json",""" +
            """"config":{"mediaType":"application/vnd.docker.container.image.v1+json","digest":"${blob(configBytes)}",""" +
            """"size":${configBytes.size}},"layers":[""" +
            """{"mediaType":"application/vnd.docker.image.rootfs.foreign.diff.tar.gzip","digest":"$foreign","size":1024,""" +
            """"urls":["https://mcr.microsoft.com/v2/windows/servercore/blobs/$foreign"]},""" +
            """{"mediaType":"application/vnd.docker.image.rootfs.diff.tar","digest":"$layerDigest","size":${layer.size}}]}"""
        val manifestBytes = manifest.encodeToByteArray()
        val manifestDigest = blob(manifestBytes)
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.writeString(
            dir.resolve("index.json"),
            """{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.docker.distribution.manifest.v2+json",""" +
                """"digest":"$manifestDigest","size":${manifestBytes.size}}]}""",
        )
    }

    private fun blob(bytes: ByteArray): String {
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val path = dir.resolve("blobs").resolve("sha256").resolve(hex)
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
        return "sha256:$hex"
    }
}
