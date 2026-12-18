package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path

class InspectCommandTest {
    @Test
    fun `inspect --uncompressed-size estimates gzip layers of an OCI layout in the plain view`(@TempDir dir: Path): Unit = runBlocking {
        val layout = writeTestLayout(dir.resolve("gz")) {
            gzip = true
            layer { file("big.txt", "b".repeat(40_000)) }
        }
        val plain = captureStdout { InspectCommand().parse(listOf("--plain", "--uncompressed-size", "oci:$layout")) }
        plain shouldContain "UncompressedSize: "
        plain shouldContain " uncompressed="
        val pretty = captureStdout { InspectCommand().parse(listOf("--uncompressed-size", "oci:$layout")) }
        pretty shouldContain "uncompressed"
        shouldThrow<UsageError> { InspectCommand().parse(listOf("--json", "--uncompressed-size", "oci:$layout")) }
    }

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
    fun `inspect --config and --json reject an artifact before reading its config, however large`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            // the descriptor claims more than the limit
            val small = "{}".encodeToByteArray()
            val claimsTooMuch = artifact(registry, Descriptor(MediaTypes.OCI_EMPTY, registry.putBlob("app", small), MAX_SIZE + 1L))
            // the descriptor claims 2 bytes, the registry sends more than the limit
            val big = ("{\"a\":\"" + "x".repeat(ManifestResponse.MAX_SIZE) + "\"}").encodeToByteArray()
            val sendsTooMuch = artifact(registry, Descriptor(MediaTypes.OCI_EMPTY, registry.putBlob("app", big), 2L))

            for (digest in listOf(claimsTooMuch, sendsTooMuch)) {
                for (mode in listOf("--config", "--json")) {
                    shouldThrow<CliExecutionError> {
                        captureStdout { InspectCommand().parse(listOf(mode, "--insecure", "${registry.authority}/app@$digest")) }
                    }.message shouldContain "not an image: this is an attestation (sbom)"
                }
            }
        }
    }

    @Test
    fun `inspect --raw of a multi-platform tag prints the index that --digest names, and the platform manifest with --platform`(): Unit =
        runBlocking {
            MockRegistry().use { registry ->
                val (index, manifests) = registry.seedIndex("app", "v1", listOf(AMD64, ARM64))
                val image = "${registry.authority}/app:v1"

                val digest = captureStdout { InspectCommand().parse(listOf("--digest", "--insecure", image)) }
                val raw = captureStdout { InspectCommand().parse(listOf("--raw", "--insecure", image)) }
                digest shouldBe index.toString()
                Digest.of(raw.encodeToByteArray()) shouldBe index

                val arm = captureStdout { InspectCommand().parse(listOf("--raw", "--insecure", "--platform", "linux/arm64", image)) }
                Digest.of(arm.encodeToByteArray()) shouldBe manifests.getValue(ARM64)
            }
        }

    @Test
    fun `inspect --referrers --platform lists the referrers of that platform's manifest`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val (index, manifests) = registry.seedIndex("app", "v1", listOf(AMD64, ARM64))
            val arm = manifests.getValue(ARM64)
            val sbom =
                Descriptor(MediaTypes.OCI_MANIFEST, artifact(registry, emptyConfig(registry)), 1, artifactType = "application/spdx+json")
            referrersTag(registry, arm, sbom)
            val image = "${registry.authority}/app:v1"

            val json = captureStdout { InspectCommand().parse(listOf("--referrers", "--insecure", "--platform", "linux/arm64", image)) }
            val output = CliJson.decodeFromString(ReferrersOutput.serializer(), json)
            output.subject shouldBe arm.toString()
            output.referrers.map { it.digest } shouldBe listOf(sbom.digest.toString())

            val all = captureStdout { InspectCommand().parse(listOf("--referrers", "--insecure", image)) }
            CliJson.decodeFromString(ReferrersOutput.serializer(), all).subject shouldBe index.toString()
        }
    }

    @Test
    fun `inspect shows the SBOMs attached to an image as OCI referrers`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val (index, manifests) = registry.seedIndex("app", "v1", listOf(AMD64, ARM64))
            val onIndex =
                Descriptor(MediaTypes.OCI_MANIFEST, artifact(registry, emptyConfig(registry)), 1, artifactType = "application/spdx+json")
            referrersTag(registry, index, onIndex)
            val image = "${registry.authority}/app:v1"

            val plain = captureStdout { InspectCommand().parse(listOf("--plain", "--insecure", "--platform", "linux/arm64", image)) }
            plain shouldContain "Attestation[sbom]: ${Digest.of(SBOM)}"
            // the kinds are listed, their content is what kirc artifact sbom and kirc artifact provenance read
            plain shouldNotContain "spdxVersion"

            val rich = captureStdout { InspectCommand().parse(listOf("--insecure", "--platform", "linux/arm64", image)) }
            rich shouldContain "Attestations (1)"

            // a referrer of the selected platform manifest shows up as well
            val onArm = Descriptor(MediaTypes.OCI_MANIFEST, artifact(registry, emptyConfig(registry), "ARM-ONLY"), 1)
            referrersTag(registry, manifests.getValue(ARM64), onArm)
            val both = captureStdout { InspectCommand().parse(listOf("--plain", "--insecure", "--platform", "linux/arm64", image)) }
            both shouldContain "Attestation[sbom]: ${Digest.of(SBOM)}"
            both shouldContain "Attestation[sbom]: ${Digest.of("""{"spdxVersion":"ARM-ONLY"}""".encodeToByteArray())}"
        }
    }

    @Test
    fun `inspect of a multi-platform archive reports the index like inspect of the registry image`(@TempDir dir: Path): Unit = runBlocking {
        MockRegistry().use { registry ->
            val (index, manifests) = registry.seedIndex("app", "v1", listOf(AMD64, ARM64))
            val archive = dir.resolve("multi.tar").toString()
            captureStdout { CopyCommand().parse(listOf("-q", "--all", "--src-insecure", "${registry.authority}/app:v1", archive)) }

            captureStdout { InspectCommand().parse(listOf("--digest", archive)) } shouldBe index.toString()
            Digest.of(captureStdout { InspectCommand().parse(listOf("--raw", archive)) }.encodeToByteArray()) shouldBe index
            val arm = captureStdout { InspectCommand().parse(listOf("--raw", "--platform", "linux/arm64", archive)) }
            Digest.of(arm.encodeToByteArray()) shouldBe manifests.getValue(ARM64)

            val json = captureStdout { InspectCommand().parse(listOf("--json", "--platform", "linux/arm64", archive)) }
            CliJson.decodeFromString(InspectOutput.serializer(), json).digest shouldBe index.toString()

            val plain = captureStdout { InspectCommand().parse(listOf("--plain", "--platform", "linux/arm64", archive)) }
            plain shouldContain "Kind: Multi-platform Index (2 entries)"
            plain shouldContain "Digest: $index"
            val rich = captureStdout { InspectCommand().parse(listOf("--platform", "linux/arm64", archive)) }
            // the tree shows short digests when full ones would not fit the terminal
            rich shouldContain manifests.getValue(AMD64).toString().removePrefix("sha256:").take(12)
            rich shouldContain manifests.getValue(ARM64).toString().removePrefix("sha256:").take(12)
        }
    }

    @Test
    fun `inspect names the platform with its variant`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedIndex("app", "v1", listOf(Platform("linux", "arm", "v6"), Platform("linux", "arm", "v7")))
            val image = "${registry.authority}/app:v1"

            val plain = captureStdout { InspectCommand().parse(listOf("--plain", "--insecure", "--platform", "linux/arm/v7", image)) }
            plain shouldContain "Platform: linux/arm/v7 (selected via --platform)"
            val rich = captureStdout { InspectCommand().parse(listOf("--insecure", "--platform", "linux/arm/v7", image)) }
            rich shouldContain "linux/arm/v7 (selected via --platform)"
        }
    }

    /** Stores [referrers] in the referrers tag of [subject], which kirc reads when the registry has no referrers API. */
    private fun referrersTag(registry: MockRegistry, subject: Digest, vararg referrers: Descriptor) {
        val index = ImageIndex(MediaTypes.OCI_INDEX, referrers.toList()).encode()
        registry.putManifest("app", MediaTypes.OCI_INDEX, index, "sha256-${subject.hex}")
    }

    private fun emptyConfig(registry: MockRegistry): Descriptor {
        val empty = "{}".encodeToByteArray()
        return Descriptor(MediaTypes.OCI_EMPTY, registry.putBlob("app", empty), empty.size.toLong())
    }

    /** Pushes an SBOM artifact manifest with [config] to `app` and returns its digest. */
    private fun artifact(registry: MockRegistry, config: Descriptor, name: String = "SPDX-2.3"): Digest {
        val sbom = """{"spdxVersion":"$name"}""".encodeToByteArray()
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
        val AMD64 = Platform("linux", "amd64")
        val ARM64 = Platform("linux", "arm64")
        val SBOM = """{"spdxVersion":"SPDX-2.3"}""".encodeToByteArray()
    }
}
