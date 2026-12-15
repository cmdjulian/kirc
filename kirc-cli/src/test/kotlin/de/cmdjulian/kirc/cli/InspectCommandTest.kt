package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream

class InspectCommandTest {
    @Test
    fun `inspect --json prints null labels and env for an image without them, like skopeo`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))

            val json = captureStdout { InspectCommand().parse(listOf("--json", "--insecure", "${registry.authority}/app:v1")) }

            json shouldContain "\"Labels\": null"
            json shouldContain "\"Env\": null"
        }
    }

    @Test
    fun `inspect --config and --json of an artifact reject a config larger than the manifest limit`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            // the descriptor claims more than the limit
            val small = "{}".encodeToByteArray()
            val claimsTooMuch = artifact(registry, Descriptor(MediaTypes.OCI_EMPTY, registry.putBlob("app", small), MAX_SIZE + 1L))
            // the descriptor claims 2 bytes, the registry sends more than the limit
            val big = ("{\"a\":\"" + "x".repeat(ManifestResponse.MAX_SIZE) + "\"}").encodeToByteArray()
            val sendsTooMuch = artifact(registry, Descriptor(MediaTypes.OCI_EMPTY, registry.putBlob("app", big), 2L))

            for (digest in listOf(claimsTooMuch, sendsTooMuch)) {
                for (mode in listOf("--config", "--json")) {
                    shouldThrow<InvalidManifestException> {
                        captureStdout { InspectCommand().parse(listOf(mode, "--insecure", "${registry.authority}/app@$digest")) }
                    }.message shouldContain "too large"
                }
            }
        }
    }

    /** Pushes an SBOM artifact manifest with [config] to `app` and returns its digest. */
    private fun artifact(registry: MockRegistry, config: Descriptor): Digest {
        val sbom = """{"spdxVersion":"SPDX-2.3"}""".encodeToByteArray()
        val manifest = ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            artifactType = "application/spdx+json",
            config = config,
            layers = listOf(Descriptor("application/spdx+json", registry.putBlob("app", sbom), sbom.size.toLong())),
        ).encode()
        return registry.putManifest("app", MediaTypes.OCI_MANIFEST, manifest)
    }

    private suspend fun captureStdout(block: suspend () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
            block()
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8).trim()
    }

    private companion object {
        const val MAX_SIZE = ManifestResponse.MAX_SIZE
    }
}
