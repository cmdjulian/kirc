package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.model.Platform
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

class DivePlatformSelectionTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `an explicit platform missing from an index layout fails instead of analysing another platform`() {
        writeLayout(indexed = true)

        val e = shouldThrow<PlatformNotFoundException> {
            runBlocking { analyzeOciLayout("oci:$dir", dir, null, Platform.LINUX_ARM64, 1) }
        }
        e.message!! shouldContain "linux/amd64"
    }

    @Test
    fun `an explicit platform not matching a single manifest layout fails`() {
        writeLayout(indexed = false)

        val e = shouldThrow<PlatformNotFoundException> {
            runBlocking { analyzeOciLayout("oci:$dir", dir, null, Platform.LINUX_ARM64, 1) }
        }
        e.message!! shouldContain "linux/amd64"
    }

    @Test
    fun `a matching explicit platform is analysed`() {
        writeLayout(indexed = true)
        val fromIndex = runBlocking { analyzeOciLayout("oci:$dir", dir, null, Platform.LINUX_AMD64, 1) }
        fromIndex.architecture shouldBe "amd64"

        writeLayout(indexed = false)
        val single = runBlocking { analyzeOciLayout("oci:$dir", dir, null, Platform.LINUX_AMD64, 1) }
        single.architecture shouldBe "amd64"
    }

    /** Writes an OCI layout with one linux/amd64 image, its root either an index or the image manifest itself. */
    private fun writeLayout(indexed: Boolean) {
        val layer = ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out).use { tar ->
                val payload = "hi".encodeToByteArray()
                val entry = TarArchiveEntry("hello.txt")
                entry.size = payload.size.toLong()
                tar.putArchiveEntry(entry)
                tar.write(payload)
                tar.closeArchiveEntry()
            }
        }.toByteArray()
        val layerDigest = blob(layer)
        val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":["$layerDigest"]},""" +
            """"history":[{"created_by":"COPY hello.txt /"}]}"""
        val configBytes = config.encodeToByteArray()
        val configDigest = blob(configBytes)
        val manifest = """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
            """"config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"$configDigest","size":${configBytes.size}},""" +
            """"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar","digest":"$layerDigest","size":${layer.size}}]}"""
        val manifestBytes = manifest.encodeToByteArray()
        val manifestDigest = blob(manifestBytes)
        val platform = if (indexed) ""","platform":{"architecture":"amd64","os":"linux"}""" else ""
        val manifestDesc = """{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"$manifestDigest",""" +
            """"size":${manifestBytes.size}$platform}"""
        val rootDesc = if (indexed) {
            val index = """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[$manifestDesc]}"""
            val indexBytes = index.encodeToByteArray()
            """{"mediaType":"application/vnd.oci.image.index.v1+json","digest":"${blob(indexBytes)}","size":${indexBytes.size}}"""
        } else {
            manifestDesc
        }
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.writeString(dir.resolve("index.json"), """{"schemaVersion":2,"manifests":[$rootDesc]}""")
    }

    private fun blob(bytes: ByteArray): String {
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val path = dir.resolve("blobs").resolve("sha256").resolve(hex)
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
        return "sha256:$hex"
    }
}
