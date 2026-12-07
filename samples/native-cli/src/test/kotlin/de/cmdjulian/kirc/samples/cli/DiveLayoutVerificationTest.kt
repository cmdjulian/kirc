package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.model.Digest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

class DiveLayoutVerificationTest {
    private val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":[]},"history":[]}"""
        .encodeToByteArray()

    // Two files; cutting the tar right after the first entry leaves a header-aligned, valid-looking archive.
    private fun layerTar(): Pair<ByteArray, Int> {
        val baos = ByteArrayOutputStream()
        var firstEntryEnd = 0
        TarArchiveOutputStream(baos).use { tar ->
            for (name in listOf("a.txt", "b.txt")) {
                val payload = name.repeat(100).encodeToByteArray()
                val entry = TarArchiveEntry(name)
                entry.size = payload.size.toLong()
                tar.putArchiveEntry(entry)
                tar.write(payload)
                tar.closeArchiveEntry()
                if (firstEntryEnd == 0) {
                    tar.flush()
                    firstEntryEnd = baos.size()
                }
            }
        }
        return baos.toByteArray() to firstEntryEnd
    }

    private fun manifestJson(layer: ByteArray): ByteArray = (
        """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
            """"config":{"mediaType":"application/vnd.oci.image.config.v1+json",""" +
            """"digest":"${Digest.of(config)}","size":${config.size}},""" +
            """"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar",""" +
            """"digest":"${Digest.of(layer)}","size":${layer.size}}]}"""
        ).encodeToByteArray()

    private fun writeOciLayout(dir: Path, layer: ByteArray, storedLayer: ByteArray) {
        val blobs = Files.createDirectories(dir.resolve("blobs").resolve("sha256"))
        val manifest = manifestJson(layer)
        Files.write(blobs.resolve(Digest.of(config).hex), config)
        Files.write(blobs.resolve(Digest.of(layer).hex), storedLayer)
        Files.write(blobs.resolve(Digest.of(manifest).hex), manifest)
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.writeString(
            dir.resolve("index.json"),
            """{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
                """"digest":"${Digest.of(manifest)}","size":${manifest.size}}]}""",
        )
    }

    private fun writeDirLayout(dir: Path, layer: ByteArray, storedLayer: ByteArray) {
        Files.write(dir.resolve("manifest.json"), manifestJson(layer))
        Files.write(dir.resolve(Digest.of(config).hex), config)
        Files.write(dir.resolve(Digest.of(layer).hex), storedLayer)
        Files.writeString(dir.resolve("version"), "Directory Transport Version: 1.1\n")
    }

    @Test
    fun `analyzeOciLayout accepts an intact layer`(@TempDir dir: Path) {
        val (layer, _) = layerTar()
        writeOciLayout(dir, layer, layer)
        val analysis = runBlocking { analyzeOciLayout("test", dir, null, null, 1) }
        analysis.layers.single().addedCount shouldBe 2
    }

    @Test
    fun `analyzeOciLayout rejects a truncated layer blob`(@TempDir dir: Path) {
        val (layer, cut) = layerTar()
        writeOciLayout(dir, layer, layer.copyOf(cut))
        shouldThrow<DigestMismatchException> { runBlocking { analyzeOciLayout("test", dir, null, null, 1) } }
    }

    @Test
    fun `analyzeDirLayout rejects a truncated layer blob`(@TempDir dir: Path) {
        val (layer, cut) = layerTar()
        writeDirLayout(dir, layer, layer.copyOf(cut))
        shouldThrow<DigestMismatchException> { runBlocking { analyzeDirLayout("test", dir, null, 1) } }
    }

    @Test
    fun `analyzeOciLayout rejects a tampered config blob`(@TempDir dir: Path) {
        val (layer, _) = layerTar()
        writeOciLayout(dir, layer, layer)
        val tampered = config.decodeToString().replace("amd64", "arm64").encodeToByteArray()
        Files.write(dir.resolve("blobs").resolve("sha256").resolve(Digest.of(config).hex), tampered)
        shouldThrow<DigestMismatchException> { runBlocking { analyzeOciLayout("test", dir, null, null, 1) } }
    }
}
