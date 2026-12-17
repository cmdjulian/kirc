package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.MaterialRoles
import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.cli.service.ProvenanceMaterial
import de.cmdjulian.kirc.cli.service.ProvenanceRequest
import de.cmdjulian.kirc.cli.service.RegistryAccess
import de.cmdjulian.kirc.cli.service.classifyMaterials
import de.cmdjulian.kirc.cli.service.dockerImage
import de.cmdjulian.kirc.cli.service.imageProvenance
import de.cmdjulian.kirc.cli.service.summarizeProvenance
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

@Timeout(120)
class ProvenanceCommandTest {
    @TempDir
    lateinit var dir: Path

    private val subject = "c64c687cbea9300178b30c95835354e34c4e4febc4badfe27102879de0483b5e"
    private val oldDigest = "1111111111111111111111111111111111111111111111111111111111111111"

    private fun fixture(name: String, registry: String, baseDigest: String): String =
        checkNotNull(ProvenanceCommandTest::class.java.getResourceAsStream("/supplychain/provenance/$name")) { name }
            .use { it.readAllBytes().decodeToString() }
            .replace("{{REGISTRY}}", registry)
            .replace("{{SUBJECT}}", subject)
            .replace("{{BASE_DIGEST}}", baseDigest)
            .replace("{{OLD_DIGEST}}", oldDigest)

    private fun predicate(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject.getValue("predicate").jsonObject

    @Test
    fun `summarizes a BuildKit SLSA v0_2 provenance`() {
        val summary = summarizeProvenance(
            "https://slsa.dev/provenance/v0.2",
            predicate(fixture("buildkit-v0.2.intoto.json", "registry.example.com", subject)),
        )

        summary.builderId shouldBe "https://github.com/example/app/actions/runs/7311894420/attempts/1"
        summary.buildType shouldBe "https://mobyproject.org/buildkit@v1"
        summary.sourceRepository shouldBe "https://github.com/example/app.git"
        summary.sourceRef shouldBe "refs/heads/main"
        summary.sourceCommit shouldBe "4a3a1c6c2b3d5e9f0a1b2c3d4e5f60718293a4b5"
        summary.entryPoint shouldBe "build/Dockerfile"
        summary.frontend shouldBe "gateway.v0"
        summary.target shouldBe "runtime"
        summary.buildArgs shouldContainExactly mapOf("GOFLAGS" to "-trimpath", "VERSION" to "1.0.0")
        summary.startedOn shouldBe "2026-11-30T09:12:01.123456789Z"
        summary.finishedOn shouldBe "2026-11-30T09:14:44.987654321Z"
        summary.reproducible shouldBe false
        summary.invocationId shouldBe "y1pv8fr1j3e0u6a6vsbpptqhc"
        summary.materials.map { it.image } shouldContainExactly
            listOf("docker/dockerfile:1.7", "registry.example.com/base:3.20", "registry.example.com/builder:1")
        summary.materials[1].digest shouldBe "sha256:$subject"
    }

    @Test
    fun `summarizes a BuildKit SLSA v1 provenance`() {
        val summary =
            summarizeProvenance("https://slsa.dev/provenance/v1", predicate(fixture("buildkit-v1.intoto.json", "r.example", subject)))

        summary.builderId.shouldBeNull()
        summary.buildType shouldBe "https://github.com/moby/buildkit/blob/master/docs/attestations/slsa-definitions.md"
        summary.sourceRepository shouldBe "https://github.com/example/app.git"
        summary.sourceRef shouldBe "v2.0.0"
        summary.sourceCommit shouldBe "9b8c7d6e5f4a3b2c1d0e9f8a7b6c5d4e3f2a1b0c"
        summary.entryPoint shouldBe "Dockerfile"
        summary.frontend shouldBe "dockerfile.v0"
        summary.buildArgs shouldContainExactly mapOf("BUILDKIT_SBOM_SCAN_STAGE" to "true", "JAVA_VERSION" to "21")
        summary.reproducible shouldBe true
        summary.invocationId shouldBe "wxvtcgvrm0k1nrh4x2f2v1o5l"
        summary.startedOn shouldBe "2026-12-01T10:00:00.5Z"
        summary.materials.map { it.image } shouldContainExactly listOf("r.example/base:3.20", "r.example/gone:1", null)
        summary.materials[2].digest shouldBe "sha1:9b8c7d6e5f4a3b2c1d0e9f8a7b6c5d4e3f2a1b0c"
    }

    @Test
    fun `summarizes a GitHub Actions workflow provenance`() {
        val predicate = Json.parseToJsonElement(
            """
            {"buildDefinition":{"buildType":"https://actions.github.io/buildtypes/workflow/v1",
              "externalParameters":{"workflow":{"ref":"refs/tags/v1.2.3","repository":"https://github.com/o/r","path":".github/workflows/release.yml"}},
              "resolvedDependencies":[{"uri":"git+https://github.com/o/r@refs/tags/v1.2.3","digest":{"gitCommit":"abc123"}}]},
             "runDetails":{"builder":{"id":"https://github.com/actions/runner/github-hosted"},"metadata":{"invocationId":"https://github.com/o/r/actions/runs/1"}}}
            """.trimIndent(),
        ).jsonObject

        val summary = summarizeProvenance("https://slsa.dev/provenance/v1", predicate)

        summary.sourceRepository shouldBe "https://github.com/o/r"
        summary.sourceRef shouldBe "refs/tags/v1.2.3"
        summary.sourceCommit shouldBe "abc123"
        summary.entryPoint shouldBe ".github/workflows/release.yml"
        summary.invocationId shouldBe "https://github.com/o/r/actions/runs/1"
        summary.materials.single().uri shouldBe "git+https://github.com/o/r@refs/tags/v1.2.3"
    }

    @Test
    fun `materials are told apart as base image, build stages, frontend and build tools`() {
        fun material(image: String) = ProvenanceMaterial("pkg:docker/$image", "sha256:$subject", image)
        val materials = listOf(
            material("docker/buildkit-syft-scanner:stable-1"),
            material("docker/dockerfile:1.15.1"),
            material("golang:1.24.3-alpine"),
            material("alpine:3.20"),
            ProvenanceMaterial("https://github.com/o/r.git#main", "sha1:abc"),
            ProvenanceMaterial("https://example.com/tool.tgz", "sha256:abc"),
        )
        val args =
            mapOf("source" to "docker/dockerfile:1.15.1", "label:org.opencontainers.image.base.name" to "docker.io/library/alpine:3.20")

        classifyMaterials(materials, args, null).map { it.role } shouldContainExactly listOf(
            MaterialRoles.BUILD_TOOL,
            MaterialRoles.FRONTEND,
            MaterialRoles.BUILD_STAGE,
            MaterialRoles.BASE_IMAGE,
            MaterialRoles.SOURCE,
            MaterialRoles.FILE,
        )
        // FROM scratch: no material is the base, the images are build stages
        classifyMaterials(materials.take(3), mapOf("cmdline" to "docker/dockerfile:1.15.1"), "scratch").map { it.role } shouldContainExactly
            listOf(MaterialRoles.BUILD_TOOL, MaterialRoles.FRONTEND, MaterialRoles.BUILD_STAGE)
        // without a base name one image is the base, several are images of unknown stage
        classifyMaterials(listOf(material("alpine:3.20")), emptyMap(), null).single().role shouldBe MaterialRoles.BASE_IMAGE
        classifyMaterials(materials.drop(2).take(2), emptyMap(), null).map { it.role } shouldContainExactly
            listOf(MaterialRoles.IMAGE, MaterialRoles.IMAGE)
        // an SBOM generator named by attest:sbom
        classifyMaterials(
            listOf(material("example/scanner:1"), material("alpine:3.20")),
            mapOf("attest:sbom" to "generator=example/scanner:1"),
            null,
        )
            .map { it.role } shouldContainExactly listOf(MaterialRoles.BUILD_TOOL, MaterialRoles.BASE_IMAGE)
        roleText(MaterialRoles.BUILD_STAGE) shouldBe "build stage"
    }

    @Test
    fun `reads image references from docker purls`() {
        dockerImage("pkg:docker/alpine@3.20?platform=linux%2Famd64") shouldBe "alpine:3.20"
        dockerImage("pkg:docker/docker/dockerfile@1") shouldBe "docker/dockerfile:1"
        dockerImage("pkg:docker/ghcr.io/org/app@sha256%3Aabc") shouldBe "ghcr.io/org/app@sha256:abc"
        dockerImage("pkg:docker/app@1?repository_url=registry.local:5000") shouldBe "registry.local:5000/app:1"
        dockerImage("pkg:docker/alpine") shouldBe "alpine"
        dockerImage("pkg:npm/left-pad@1").shouldBeNull()
        dockerImage("https://github.com/x").shouldBeNull()
    }

    @Test
    fun `provenance of a registry image checks whether the base image tags moved`() {
        MiniRegistry().use { registry ->
            registry.tagImage("base", "3.20", Platform("linux", "amd64"))
            val baseDigest = Digest.of(registry.manifest("base", "3.20").shouldNotBeNull().second).hex
            registry.tagImage("builder", "1", Platform("linux", "amd64"))
            val layout = writeAlpineLayout(dir.resolve("app"))
            // the frontend, and the final stage's base named by the build's base.name label
            val statement = fixture("buildkit-v0.2.intoto.json", registry.authority, baseDigest)
                .replace("pkg:docker/docker/dockerfile@1.7", "pkg:docker/${registry.authority}/dockerfile@1.7")
                .replace("docker/dockerfile:1.7", "${registry.authority}/dockerfile:1.7")
                .replace(
                    "\"label:org.opencontainers.image.source\"",
                    "\"label:org.opencontainers.image.base.name\": \"${registry.authority}/base:3.20\", \"label:org.opencontainers.image.source\"",
                )
            attachBuildKitAttestations(layout, listOf("https://slsa.dev/provenance/v0.2" to statement.encodeToByteArray()))
            val reference = pushLayout(registry, layout, "app", "1.0")

            val plain = runKirc("artifact", "provenance", "--plain", "--insecure", reference)

            plain.status shouldBe 0
            val out = plain.out
            out shouldContain "provenance:   https://slsa.dev/provenance/v0.2 from BuildKit attestation sha256:"
            out shouldContain "builder:      https://github.com/example/app/actions/runs/7311894420/attempts/1"
            out shouldContain "commit:       4a3a1c6c2b3d5e9f0a1b2c3d4e5f60718293a4b5"
            out shouldContain "entry point:  build/Dockerfile"
            out shouldContain "  VERSION=1.0.0"
            out shouldContain "  base-image ${registry.authority}/base:3.20 sha256:$baseDigest  [current]"
            out shouldContain "  build-stage ${registry.authority}/builder:1 sha256:$oldDigest  [updated: tag now at sha256:"
            // the frontend is no base image: listed, not looked up
            out shouldContain
                "  frontend ${registry.authority}/dockerfile:1.7 sha256:a57df69d0ea827fb7266491f2813635de6f17269be881f696fbfdf2d83dda33e\n"

            val rich = runKirc("artifact", "provenance", "--insecure", reference)
            rich.status shouldBe 0
            rich.out shouldContain "Provenance"
            rich.out shouldContain "Materials (3)"
            rich.out shouldContain "build stage"
            rich.out shouldContain "✔ current"
            rich.out shouldContain "⚠ moved to"
            rich.out shouldContain "A build stage moved since the build (build-time only)."
            rich.out shouldContain "VERSION"
            rich.out.lines().maxOf { it.length } shouldBeLessThanOrEqual 80

            val unchecked =
                Json.parseToJsonElement(
                    runKirc("artifact", "provenance", "--json", "--insecure", "--no-check-base", reference).out,
                ).jsonObject
            unchecked.getValue("origin").jsonPrimitive.content shouldBe "buildkit-attestation"
            unchecked.getValue("materials").jsonArray.none { "baseImage" in it.jsonObject } shouldBe true
        }
    }

    @Test
    fun `a v1 provenance of an OCI layout matches a base image by the platform manifest of its index`() {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"), "base")
            val arm64 = registry.image(Platform("linux", "arm64"), "base")
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode()
            registry.putManifest("base", "3.20", MediaTypes.OCI_INDEX, index)
            val layout = writeAlpineLayout(dir.resolve("v1"))
            val statement = fixture("buildkit-v1.intoto.json", registry.authority, arm64.digest.hex)
            attachBuildKitAttestations(layout, listOf("https://slsa.dev/provenance/v1" to statement.encodeToByteArray()))

            val summary = runBlocking { imageProvenance(ProvenanceRequest("oci:$layout", access = insecure())) }

            summary.origin shouldBe "buildkit-attestation"
            summary.reproducible shouldBe true
            summary.materials.map { it.baseImage?.status } shouldContainExactly listOf("current", "missing", null)
        }
    }

    @Test
    fun `base images by digest are pinned and without digest unknown`() {
        MiniRegistry().use { registry ->
            val layout = writeAlpineLayout(dir.resolve("pinned"))
            val statement = """{"_type":"https://in-toto.io/Statement/v1","predicateType":"https://slsa.dev/provenance/v0.2","subject":[],
                |"predicate":{"builder":{"id":"b"},"materials":[{"uri":"pkg:docker/${registry.authority}/x@sha256%3A$subject"},
                |{"uri":"pkg:docker/${registry.authority}/y@1"}]}}
            """.trimMargin()
            attachBuildKitAttestations(layout, listOf("https://slsa.dev/provenance/v0.2" to statement.encodeToByteArray()))

            val summary = runBlocking { imageProvenance(ProvenanceRequest("oci:$layout", access = insecure())) }

            summary.materials.map { it.baseImage?.status } shouldContainExactly listOf("pinned", "unknown")
            summary.materials[1].baseImage?.message shouldBe "the provenance records no digest"
        }
    }

    @Test
    fun `an image without provenance fails with a hint`() {
        val run = runKirc("artifact", "provenance", "oci:${writeAlpineLayout(dir.resolve("none"))}")

        run.status shouldBe 1
        run.stderr shouldContain "has no SLSA provenance"
        run.stderr shouldContain "hint: provenance is attached as a BuildKit attestation"
    }

    @Test
    fun `an attestation without a provenance statement is noted`(): Unit = runBlocking {
        val layout = writeAlpineLayout(dir.resolve("broken"))
        attachBuildKitAttestations(layout, listOf("https://slsa.dev/provenance/v1" to """{"predicateType":"x"}""".encodeToByteArray()))

        shouldThrow<OperationFailedException> { imageProvenance(ProvenanceRequest("oci:$layout")) }.message shouldContain
            "holds no SLSA provenance statement"
    }

    private fun insecure() = RegistryAccess(insecure = true)
}
