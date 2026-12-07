package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

class DivePlatformTest {
    @Test
    fun `analyzeOciLayout picks the platform the lenient matcher prefers, not the first index entry`(@TempDir dir: Path) {
        val layout = OciLayoutBuilder(dir)
        val amd64 = layout.image("amd64", null)
        val armV8 = layout.image("arm", "v8")
        layout.index(amd64 to "linux/amd64", armV8 to "linux/arm/v8")

        // like `docker pull --platform linux/arm64`, arm64 runs arm/v8 when there is no arm64 image
        val analysis = runBlocking { analyzeOciLayout("test", dir, null, Platform.parse("linux/arm64"), 1) }

        analysis.architecture shouldBe "arm"
        analysis.digest shouldBe armV8
    }

    @Test
    fun `analyzeOciLayout fails if an explicit platform has no match in the index`(@TempDir dir: Path) {
        val layout = OciLayoutBuilder(dir)
        val amd64 = layout.image("amd64", null)
        val armV8 = layout.image("arm", "v8")
        layout.index(amd64 to "linux/amd64", armV8 to "linux/arm/v8")

        val error = shouldThrow<PlatformNotFoundException> {
            runBlocking { analyzeOciLayout("test", dir, null, Platform.parse("linux/s390x"), 1) }
        }
        error.message shouldContain "linux/s390x"
    }

    /** Writes a minimal OCI layout with layer-less images. */
    private class OciLayoutBuilder(private val dir: Path) {
        private val sizes = HashMap<String, Int>()

        private fun blob(content: String): Pair<String, Int> {
            val bytes = content.toByteArray()
            val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val blobDir = dir.resolve("blobs").resolve("sha256")
            Files.createDirectories(blobDir)
            Files.write(blobDir.resolve(hex), bytes)
            return "sha256:$hex" to bytes.size
        }

        /** Writes the config and manifest of an image, returns the manifest digest. */
        fun image(architecture: String, variant: String?): String {
            val variantJson = variant?.let { ""","variant":"$it"""" }.orEmpty()
            val (configDigest, configSize) = blob(
                """{"architecture":"$architecture"$variantJson,"os":"linux","rootfs":{"type":"layers","diff_ids":[]},"config":{}}""",
            )
            val (manifestDigest, manifestSize) = blob(
                """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
                    """"config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"$configDigest","size":$configSize},""" +
                    """"layers":[]}""",
            )
            sizes[manifestDigest] = manifestSize
            return manifestDigest
        }

        fun index(vararg entries: Pair<String, String>) {
            val manifests = entries.joinToString(",") { (digest, platform) ->
                val parts = platform.split('/')
                val variantJson = parts.getOrNull(2)?.let { ""","variant":"$it"""" }.orEmpty()
                """{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"$digest","size":${sizes.getValue(digest)},""" +
                    """"platform":{"os":"${parts[0]}","architecture":"${parts[1]}"$variantJson}}"""
            }
            val (indexDigest, indexSize) = blob(
                """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[$manifests]}""",
            )
            Files.writeString(
                dir.resolve("index.json"),
                """{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.index.v1+json",""" +
                    """"digest":"$indexDigest","size":$indexSize}]}""",
            )
            Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        }
    }
}
