package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

class InspectAttestationTest {
    @Test
    fun `an attestation blob larger than its descriptor claims is not read into memory or shown`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val small = """{"predicate":"SMALL-STATEMENT"}""".encodeToByteArray()
            // the descriptor claims 100 bytes, the blob behind its digest is 600 KiB (above the 512 KiB display limit)
            val big = ("""{"predicate":"BIG-STATEMENT","padding":"""" + "x".repeat(600 * 1024) + "\"}").encodeToByteArray()
            val empty = "{}".encodeToByteArray()
            val manifest = ImageManifest(
                schemaVersion = 2,
                mediaType = MediaTypes.OCI_MANIFEST,
                config = Descriptor("application/vnd.oci.empty.v1+json", registry.seedBlob(REPO, empty), empty.size.toLong()),
                layers = listOf(
                    Descriptor(IN_TOTO, registry.seedBlob(REPO, small), small.size.toLong(), annotations = PROVENANCE),
                    Descriptor(IN_TOTO, registry.seedBlob(REPO, big), 100L, annotations = PROVENANCE),
                ),
            ).encode()
            val digest = registry.seedManifest(REPO, MediaTypes.OCI_MANIFEST, manifest)

            val out = captureStdout {
                InspectCommand().parse(listOf("--plain", "--insecure", "${registry.authority}/$REPO@$digest"))
            }

            out shouldContain "SMALL-STATEMENT"
            out shouldNotContain "BIG-STATEMENT"
        }
    }

    private suspend fun captureStdout(block: suspend () -> Unit): String {
        val buffer = ByteArrayOutputStream()
        val previous = System.out
        try {
            System.setOut(PrintStream(buffer, true, Charsets.UTF_8))
            block()
        } finally {
            System.setOut(previous)
        }
        return buffer.toString(Charsets.UTF_8)
    }

    private companion object {
        const val REPO = "inspect/app"
        const val IN_TOTO = "application/vnd.in-toto+json"
        val PROVENANCE = mapOf("in-toto.io/predicate-type" to "https://slsa.dev/provenance/v0.2")
    }
}
