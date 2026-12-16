package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** W61: dive refuses artifacts (signatures, attestations) instead of reporting them as an empty, 100% efficient image. */
class DiveArtifactTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `an artifact with an empty config is refused`() {
        writeLayout(MediaTypes.OCI_EMPTY, "{}", "application/vnd.example+json", """{"hello":"world"}""")

        val e = shouldThrow<OperationFailedException> { runBlocking { analyzeOciLayout("oci:$dir", dir, null, null, 1) } }

        e.message!! shouldContain "not a container image"
        e.message!! shouldContain MediaTypes.OCI_EMPTY
    }

    @Test
    fun `a signature whose config is an image config but whose layer is no tar is refused`() {
        // the shape of a cosign `sha256-<digest>.sig` manifest
        val config = """{"architecture":"","os":"","rootfs":{"type":"layers","diff_ids":[]},"config":{}}"""
        val signature = "application/vnd.dev.cosign.simplesigning.v1+json"
        writeLayout(MediaTypes.OCI_CONFIG, config, signature, """{"critical":{}}""")

        val fromLayout = shouldThrow<OperationFailedException> { runBlocking { analyzeOciLayout("oci:$dir", dir, null, null, 1) } }
        fromLayout.message!! shouldContain "not a container image"
        fromLayout.message!! shouldContain signature

        // archives and the docker daemon go through an image source
        val fromSource = shouldThrow<OperationFailedException> {
            runBlocking { analyzeImageSource("oci:$dir", ImageSource.ociLayout(dir), null, null, 1) }
        }
        fromSource.message!! shouldContain "not a container image"
    }

    private fun writeLayout(configType: String, config: String, layerType: String, layer: String) {
        val configBytes = config.encodeToByteArray()
        val layerBytes = layer.encodeToByteArray()
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor(configType, blob(configBytes), configBytes.size.toLong()),
            listOf(Descriptor(layerType, blob(layerBytes), layerBytes.size.toLong())),
        ).encode()
        val manifestDigest = blob(manifest)
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.writeString(
            dir.resolve("index.json"),
            """{"schemaVersion":2,"manifests":[{"mediaType":"${MediaTypes.OCI_MANIFEST}","digest":"$manifestDigest",""" +
                """"size":${manifest.size}}]}""",
        )
    }

    private fun blob(bytes: ByteArray): Digest {
        val digest = Digest.of(bytes)
        val path = dir.resolve("blobs").resolve("sha256").resolve(digest.hex)
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
        return digest
    }
}
