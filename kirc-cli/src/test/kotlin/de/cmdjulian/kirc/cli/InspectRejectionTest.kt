package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.cli.mcp.McpTestClient
import de.cmdjulian.kirc.cli.mcp.isError
import de.cmdjulian.kirc.cli.mcp.kircMcpServer
import de.cmdjulian.kirc.cli.mcp.text
import de.cmdjulian.kirc.cli.service.nonImageError
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/** `inspect` shows images only: attestations, signatures and other artifacts are rejected with a pointer to their command. */
class InspectRejectionTest {
    @Test
    fun `a BuildKit attestation manifest is rejected in every mode with hints to sbom and provenance`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val attestation = buildKitAttestation(registry)
            val reference = "${registry.authority}/$REPO@$attestation"
            for (mode in MODES) {
                val error = shouldThrow<CliExecutionError> { InspectCommand().parse(mode + listOf("--insecure", reference)) }
                withClue(mode) {
                    error.statusCode shouldBe 1
                    error.message shouldContain "not an image: this is an attestation (sbom, provenance)"
                    error.message shouldContain
                        "hint: kirc artifact sbom ${registry.authority}/$REPO:TAG / kirc artifact provenance ${registry.authority}/$REPO:TAG"
                }
            }
        }
    }

    @Test
    fun `the index of an image still lists its BuildKit attestation entry with the kinds`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val image = registry.seedImage(REPO, "img", Platform("linux", "amd64"))
            val attestation = buildKitAttestation(registry)
            val index = ImageIndex(
                MediaTypes.OCI_INDEX,
                listOf(
                    Descriptor(MediaTypes.OCI_MANIFEST, image, 1, platform = Platform("linux", "amd64")),
                    Descriptor(
                        MediaTypes.OCI_MANIFEST,
                        attestation,
                        1,
                        annotations = mapOf(
                            "vnd.docker.reference.type" to "attestation-manifest",
                            "vnd.docker.reference.digest" to image.toString(),
                        ),
                        platform = Platform("unknown", "unknown"),
                    ),
                ),
            ).encode()
            registry.putManifest(REPO, MediaTypes.OCI_INDEX, index, "v1")

            // the index has amd64 only: selected explicitly, so it does not depend on the architecture of this machine
            val rich = captureStdout {
                InspectCommand().parse(listOf("--insecure", "--platform", "linux/amd64", "${registry.authority}/$REPO:v1"))
            }
            rich shouldContain "attestation → linux/amd64  [sbom] [provenance]"
            rich shouldContain attestation.toString().removePrefix("sha256:").take(12)
        }
    }

    @Test
    fun `a referrer artifact names its subject in the hint`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val subject = registry.seedImage(REPO, "img", Platform("linux", "amd64"))
            val sbom = """{"spdxVersion":"SPDX-2.3"}""".encodeToByteArray()
            val manifest = ImageManifest(
                mediaType = MediaTypes.OCI_MANIFEST,
                artifactType = "application/spdx+json",
                config = emptyConfig(registry),
                layers = listOf(Descriptor("application/spdx+json", registry.putBlob(REPO, sbom), sbom.size.toLong())),
                subject = Descriptor(MediaTypes.OCI_MANIFEST, subject, 1),
            ).encode()
            val digest = registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest)

            val error = shouldThrow<CliExecutionError> {
                InspectCommand().parse(listOf("--insecure", "${registry.authority}/$REPO@$digest"))
            }
            error.message shouldContain "not an image: this is an attestation (sbom)"
            error.message shouldContain "hint: kirc artifact sbom ${registry.authority}/$REPO@$subject"
            error.message shouldNotContain "provenance"
        }
    }

    @Test
    fun `a cosign signature, also by its sig tag, points to verify`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val subject = registry.seedImage(REPO, "img", Platform("linux", "amd64"))
            val payload = """{"critical":{}}""".encodeToByteArray()
            val config = "{}".encodeToByteArray()
            val manifest = ImageManifest(
                mediaType = MediaTypes.OCI_MANIFEST,
                config = Descriptor(MediaTypes.OCI_CONFIG, registry.putBlob(REPO, config), config.size.toLong()),
                layers = listOf(
                    Descriptor(COSIGN_SIMPLE_SIGNING, registry.putBlob(REPO, payload), payload.size.toLong()),
                ),
            ).encode()
            registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest, "sha256-${subject.hex}.sig")

            for (mode in MODES) {
                val error = shouldThrow<CliExecutionError> {
                    InspectCommand().parse(mode + listOf("--insecure", "${registry.authority}/$REPO:sha256-${subject.hex}.sig"))
                }
                withClue(mode) {
                    error.message shouldContain "not an image: this is a signature (cosign / Sigstore)"
                    error.message shouldContain "hint: kirc verify ${registry.authority}/$REPO:TAG"
                }
            }
        }
    }

    @Test
    fun `any other artifact is rejected by its artifact type`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val chart = "chart".encodeToByteArray()
            val config = """{"name":"demo"}""".encodeToByteArray()
            val manifest = ImageManifest(
                mediaType = MediaTypes.OCI_MANIFEST,
                config = Descriptor(HELM_CONFIG, registry.putBlob(REPO, config), config.size.toLong()),
                layers = listOf(Descriptor(HELM_CHART, registry.putBlob(REPO, chart), chart.size.toLong())),
            ).encode()
            registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest, "chart")

            val error = shouldThrow<CliExecutionError> {
                InspectCommand().parse(listOf("--json", "--insecure", "${registry.authority}/$REPO:chart"))
            }
            error.message shouldBe "kirc: not an image: this is an artifact (Helm chart, $HELM_CONFIG)\n" +
                "hint: kirc artifact show ${registry.authority}/$REPO:chart"
        }
    }

    @Test
    fun `the MCP inspect tool rejects an attestation with the hint`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val attestation = buildKitAttestation(registry)
            McpTestClient().use { client ->
                client.start(kircMcpServer(readOnly = true))
                client.initialize()
                val result = client.callTool(
                    "inspect",
                    buildJsonObject {
                        put("image", "${registry.authority}/$REPO@$attestation")
                        put("insecure", true)
                    },
                )
                result.isError.shouldBeTrue()
                result.text shouldContain "not an image: this is an attestation (sbom, provenance)"
                result.text shouldContain "artifact_sbom ${registry.authority}"
                result.text shouldNotContain "kirc artifact"
            }
        }
    }

    @Test
    fun `nonImageError accepts OCI and Docker images and names every artifact`() {
        val digest = Digest.of("x".encodeToByteArray())
        fun manifest(config: String, vararg layers: Descriptor, artifactType: String? = null) = ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            artifactType = artifactType,
            config = Descriptor(config, digest, 1),
            layers = layers.toList(),
        )
        nonImageError(manifest(MediaTypes.OCI_CONFIG, Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, digest, 1)), "r").shouldBeNull()
        nonImageError(manifest(MediaTypes.DOCKER_CONFIG, Descriptor(MediaTypes.DOCKER_LAYER_GZIP, digest, 1)), "r").shouldBeNull()
        nonImageError(manifest(MediaTypes.DOCKER_CONFIG, Descriptor(MediaTypes.DOCKER_FOREIGN_LAYER_GZIP, digest, 1)), "r").shouldBeNull()
        nonImageError(manifest(MediaTypes.OCI_CONFIG), "r").shouldBeNull()

        val bundle = manifest(
            MediaTypes.OCI_EMPTY,
            Descriptor("application/vnd.dev.sigstore.bundle.v0.3+json", digest, 1),
            artifactType = "application/vnd.dev.sigstore.bundle.v0.3+json",
        )
        nonImageError(bundle, "r") shouldContain "hint: kirc verify r:TAG"
        val cache = manifest("application/vnd.buildkit.cacheconfig.v0", Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, digest, 1))
        nonImageError(cache, "r") shouldBe
            "not an image: this is an artifact (BuildKit cache, application/vnd.buildkit.cacheconfig.v0)\nhint: kirc artifact show r"
        val provenance = manifest(
            MediaTypes.OCI_CONFIG,
            Descriptor(MediaTypes.IN_TOTO, digest, 1, annotations = mapOf(PREDICATE to "https://slsa.dev/provenance/v1")),
        )
        nonImageError(provenance, "r") shouldBe "not an image: this is an attestation (provenance)\nhint: kirc artifact provenance r:TAG"
    }

    /** Pushes a BuildKit attestation manifest (an SPDX SBOM and SLSA provenance) to [REPO] and returns its digest. */
    private fun buildKitAttestation(registry: MockRegistry): Digest {
        val sbom = """{"predicateType":"https://spdx.dev/Document"}""".encodeToByteArray()
        val provenance = """{"predicateType":"https://slsa.dev/provenance/v0.2"}""".encodeToByteArray()
        val config = "{}".encodeToByteArray()
        val manifest = ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            config = Descriptor(MediaTypes.OCI_CONFIG, registry.putBlob(REPO, config), config.size.toLong()),
            layers = listOf(
                Descriptor(
                    MediaTypes.IN_TOTO,
                    registry.putBlob(REPO, sbom),
                    sbom.size.toLong(),
                    annotations = mapOf(PREDICATE to "https://spdx.dev/Document"),
                ),
                Descriptor(
                    MediaTypes.IN_TOTO,
                    registry.putBlob(REPO, provenance),
                    provenance.size.toLong(),
                    annotations = mapOf(PREDICATE to "https://slsa.dev/provenance/v0.2"),
                ),
            ),
        ).encode()
        return registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest)
    }

    private fun emptyConfig(registry: MockRegistry): Descriptor {
        val empty = "{}".encodeToByteArray()
        return Descriptor(MediaTypes.OCI_EMPTY, registry.putBlob(REPO, empty), empty.size.toLong())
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
        const val PREDICATE = "in-toto.io/predicate-type"
        const val COSIGN_SIMPLE_SIGNING = "application/vnd.dev.cosign.simplesigning.v1+json"
        const val HELM_CONFIG = "application/vnd.cncf.helm.config.v1+json"
        const val HELM_CHART = "application/vnd.cncf.helm.chart.content.v1.tar+gzip"
        val MODES = listOf(
            emptyList(),
            listOf("--plain"),
            listOf("--json"),
            listOf("--raw"),
            listOf("--config"),
            listOf("--digest"),
            listOf("--referrers"),
        )
    }
}
