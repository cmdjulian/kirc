package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** dive picks the image of an index like the library does (`kirc pull`, `kirc cp`), not by a resolution of its own. */
class DivePlatformResolutionTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `index entries without platform are matched by the platform of their config`() {
        val (_, amd64) = writeLayoutWithoutEntryPlatforms()

        val analysis = runBlocking { analyzeOciLayout("oci:$dir", dir, null, Platform.LINUX_AMD64, 1) }

        analysis.architecture shouldBe "amd64"
        analysis.digest shouldBe amd64
    }

    @Test
    fun `without a platform the host platform is picked from index entries without platform`() {
        val host = Platform.current()
        assumeTrue(host.os == "linux" && host.architecture in setOf("amd64", "arm64"))
        val (arm64, amd64) = writeLayoutWithoutEntryPlatforms()

        val analysis = runBlocking { analyzeOciLayout("oci:$dir", dir, null, null, 1) }

        analysis.digest shouldBe if (host.architecture == "amd64") amd64 else arm64
    }

    @Test
    fun `an image source whose index entries have no platform copies the image dive picked`() {
        val (_, amd64) = writeLayoutWithoutEntryPlatforms()

        val analysis = runBlocking {
            analyzeImageSource("oci:$dir", ImageSource.ociLayout(dir), null, Platform.LINUX_AMD64, 1)
        }

        analysis.architecture shouldBe "amd64"
        analysis.digest shouldBe amd64
        analysis.layers.single().command shouldBe "COPY amd64 /"
    }

    @Test
    fun `a nested index is flattened`() {
        val arm64 = image("arm64")
        val amd64 = image("amd64")
        val inner = index(listOf(manifestEntry(amd64, "amd64"), manifestEntry(arm64, "arm64")))
        val outer = index(listOf(indexEntry(inner)))
        writeRoot(indexEntry(outer))

        val analysis = runBlocking { analyzeOciLayout("oci:$dir", dir, null, Platform.LINUX_ARM64, 1) }

        analysis.digest shouldBe arm64.first
    }

    /** An index of a linux/arm64 and a linux/amd64 image (in that order) whose entries carry no platform. */
    private fun writeLayoutWithoutEntryPlatforms(): Pair<String, String> {
        val arm64 = image("arm64")
        val amd64 = image("amd64")
        writeRoot(indexEntry(index(listOf(manifestEntry(arm64, null), manifestEntry(amd64, null)))))
        return arm64.first to amd64.first
    }

    /** Writes an image of [architecture] with one layer; returns its manifest digest and size. */
    private fun image(architecture: String): Pair<String, Int> {
        val layer = ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out).use { tar ->
                val payload = architecture.encodeToByteArray()
                tar.putArchiveEntry(TarArchiveEntry("arch.txt").also { it.size = payload.size.toLong() })
                tar.write(payload)
                tar.closeArchiveEntry()
            }
        }.toByteArray()
        val layerDigest = blob(layer)
        val config = """{"architecture":"$architecture","os":"linux","rootfs":{"type":"layers","diff_ids":["$layerDigest"]},""" +
            """"history":[{"created_by":"COPY $architecture /"}]}"""
        val configBytes = config.encodeToByteArray()
        val manifest = """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
            """"config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"${blob(configBytes)}",""" +
            """"size":${configBytes.size}},"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar",""" +
            """"digest":"$layerDigest","size":${layer.size}}]}"""
        val manifestBytes = manifest.encodeToByteArray()
        return blob(manifestBytes) to manifestBytes.size
    }

    private fun manifestEntry(manifest: Pair<String, Int>, architecture: String?): String {
        val platform = architecture?.let { ""","platform":{"architecture":"$it","os":"linux"}""" }.orEmpty()
        return """{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"${manifest.first}",""" +
            """"size":${manifest.second}$platform}"""
    }

    private fun index(entries: List<String>): Pair<String, Int> {
        val bytes =
            """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[${entries.joinToString(",")}]}"""
                .encodeToByteArray()
        return blob(bytes) to bytes.size
    }

    private fun indexEntry(index: Pair<String, Int>): String =
        """{"mediaType":"application/vnd.oci.image.index.v1+json","digest":"${index.first}","size":${index.second}}"""

    private fun writeRoot(entry: String) {
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.writeString(dir.resolve("index.json"), """{"schemaVersion":2,"manifests":[$entry]}""")
    }

    private fun blob(bytes: ByteArray): String {
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val path = dir.resolve("blobs").resolve("sha256").resolve(hex)
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
        return "sha256:$hex"
    }
}
