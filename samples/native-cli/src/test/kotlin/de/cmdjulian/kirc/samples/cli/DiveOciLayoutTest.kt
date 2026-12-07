package de.cmdjulian.kirc.samples.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

class DiveOciLayoutTest {
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun writeBlob(layout: Path, bytes: ByteArray): String {
        val hex = sha256(bytes)
        val dir = layout.resolve("blobs").resolve("sha256")
        Files.createDirectories(dir)
        Files.write(dir.resolve(hex), bytes)
        return "sha256:$hex"
    }

    private fun layerTar(fileName: String): ByteArray {
        val out = ByteArrayOutputStream()
        TarArchiveOutputStream(out).use { tar ->
            val content = fileName.toByteArray()
            val entry = TarArchiveEntry(fileName)
            entry.size = content.size.toLong()
            tar.putArchiveEntry(entry)
            tar.write(content)
            tar.closeArchiveEntry()
        }
        return out.toByteArray()
    }

    /** Writes a single-layer image into [layout] and returns its index.json manifest entry. */
    private fun writeImage(layout: Path, name: String, architecture: String): String {
        val layer = layerTar("$name.txt")
        val layerDigest = writeBlob(layout, layer)
        val config = """
            {"architecture":"$architecture","os":"linux","rootfs":{"type":"layers","diff_ids":["$layerDigest"]},"config":{}}
        """.trimIndent().toByteArray()
        val configDigest = writeBlob(layout, config)
        val manifest = """
            {"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",
            "config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"$configDigest","size":${config.size}},
            "layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar","digest":"$layerDigest","size":${layer.size}}]}
        """.trimIndent().toByteArray()
        val manifestDigest = writeBlob(layout, manifest)
        return """
            {"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"$manifestDigest","size":${manifest.size},
            "annotations":{"org.opencontainers.image.ref.name":"$name"}}
        """.trimIndent()
    }

    private fun writeLayout(layout: Path, vararg images: Pair<String, String>) {
        val entries = images.map { (name, arch) -> writeImage(layout, name, arch) }
        Files.writeString(layout.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.writeString(
            layout.resolve("index.json"),
            """{"schemaVersion":2,"manifests":[${entries.joinToString(",")}]}""",
        )
    }

    @Test
    fun `analyzeOciLayout refuses to guess when a layout holds several images`(@TempDir layout: Path): Unit = runBlocking {
        writeLayout(layout, "alpine" to "amd64", "nginx" to "arm64")

        val error = shouldThrow<IllegalArgumentException> {
            analyzeOciLayout("oci:$layout", layout, null, null, 1)
        }

        error.message shouldContain "holds 2 images"
        error.message shouldContain "alpine"
        error.message shouldContain "nginx"
    }

    @Test
    fun `analyzeOciLayout analyses the single image or the named one`(@TempDir single: Path, @TempDir multi: Path): Unit = runBlocking {
        writeLayout(single, "alpine" to "amd64")
        analyzeOciLayout("oci:$single", single, null, null, 1).architecture shouldBe "amd64"

        writeLayout(multi, "alpine" to "amd64", "nginx" to "arm64")
        analyzeOciLayout("oci:$multi:nginx", multi, "nginx", null, 1).architecture shouldBe "arm64"
        shouldThrow<IllegalArgumentException> {
            analyzeOciLayout("oci:$multi:redis", multi, "redis", null, 1)
        }.message shouldContain "alpine, nginx"
    }
}
