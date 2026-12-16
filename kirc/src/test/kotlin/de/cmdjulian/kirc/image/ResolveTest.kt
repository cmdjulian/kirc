package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** [ImageOperations.resolve] and friends against a [FakeRegistry]. */
@Timeout(60)
class ResolveTest {
    private val registry = FakeRegistry()
    private val client: RegistryClient = registry.client()
    private val images = client.images()

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val armV7 = Platform("linux", "arm", "v7")
    private val armV6 = Platform("linux", "arm", "v6")

    @Test
    fun `resolves the platform of an index and skips attestations`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image)
        // attestation manifests come first, they must never be chosen
        val withAttestationsFirst = ImageBuilder.index(
            image.manifests.keys.filter {
                it != image.digest
            }.map { digest -> sub(image, digest) }.sortedBy { if (it.root.platform?.os == "unknown") 0 else 1 },
        )
        registry.put("first", withAttestationsFirst)

        for (repo in listOf("app", "first")) {
            val resolved = images.resolve(registry.reference(repo), arm64)
            resolved.platform shouldBe arm64
            resolved.manifest.mediaType shouldBe MediaTypes.OCI_MANIFEST
            resolved.config.parsed.architecture shouldBe "arm64"
            resolved.indexDigest shouldBe registry.manifest(repo, "latest")!!.bytes.let(Digest::of)
            resolved.digest shouldBe resolved.indexDigest
            resolved.imageManifest.layers shouldHaveSize 2
            resolved.descriptor.platform shouldBe arm64
        }
    }

    @Test
    fun `follows nested indexes`() {
        val amd = ImageBuilder.image(amd64)
        val arm = ImageBuilder.image(arm64)
        val inner = ImageBuilder.index(listOf(arm, ImageBuilder.attestation(arm)))
        val outer = ImageBuilder.index(listOf(amd, inner))
        registry.put("nested", outer)

        val resolved = images.resolve(registry.reference("nested"), arm64)

        resolved.manifestDigest shouldBe arm.digest
        resolved.indexDigest shouldBe outer.digest
        images.resolveAll(registry.reference("nested")).map { it.platform }.shouldContainExactly(amd64, arm64)
    }

    @Test
    fun `index entries without platform get the platform of their config`() {
        val index =
            ImageBuilder.index(
                listOf(ImageBuilder.image(amd64), ImageBuilder.image(arm64), ImageBuilder.image(armV7)),
                withPlatforms = false,
            )
        registry.put("noplatform", index)

        images.resolve(registry.reference("noplatform"), armV7).config.parsed.variant shouldBe "v7"
        images.resolve(registry.reference("noplatform"), arm64).platform shouldBe arm64
        images.resolveAll(registry.reference("noplatform")).map { it.platform }.shouldContainExactly(amd64, arm64, armV7)
    }

    @Test
    fun `an image whose artifact type is its config type is an image, like Chainguard's`() {
        val amd = ImageBuilder.image(amd64)
        val arm = ImageBuilder.image(arm64)
        val sbom = ImageBuilder.image(arm64)
        val entries = listOf(
            TestImage(amd.root.copy(artifactType = MediaTypes.OCI_CONFIG), amd.manifests, amd.blobs),
            TestImage(arm.root.copy(artifactType = MediaTypes.DOCKER_CONFIG), arm.manifests, arm.blobs),
            // a real artifact stays skipped
            TestImage(sbom.root.copy(artifactType = "application/spdx+json"), sbom.manifests, sbom.blobs),
        )
        registry.put("chainguard", ImageBuilder.index(entries))

        images.resolveAll(registry.reference("chainguard")).map { it.platform }.shouldContainExactly(amd64, arm64)
        images.resolve(registry.reference("chainguard"), amd64).manifestDigest shouldBe amd.digest
    }

    @Test
    fun `attestations are skipped by either marker alone and by their config`() {
        val amd = ImageBuilder.image(amd64)
        val arm = ImageBuilder.image(arm64)
        val attestation = ImageBuilder.attestation(amd)
        val variants = mapOf(
            // only the reference-type annotation, with a real-looking platform
            "annotation" to attestation.root.copy(platform = amd64),
            // only unknown/unknown
            "unknown" to attestation.root.copy(annotations = emptyMap()),
            // neither: the config's unknown/unknown gives it away
            "neither" to attestation.root.copy(annotations = emptyMap(), platform = null),
        )
        for ([name, root] in variants) {
            val marked = TestImage(root, attestation.manifests, attestation.blobs)
            // the attestation comes first, it must never be chosen
            registry.put(name, ImageBuilder.index(listOf(marked, amd, arm)))

            withClue(name) { images.resolveAll(registry.reference(name)).map { it.platform }.shouldContainExactly(amd64, arm64) }
            withClue(name) { images.resolve(registry.reference(name), amd64).manifestDigest shouldBe amd.digest }
        }
    }

    @Test
    fun `arm variants are matched like containerd does`() {
        val v6 = ImageBuilder.image(armV6)
        val v7 = ImageBuilder.image(armV7)
        val a64 = ImageBuilder.image(arm64)
        registry.put("all-arm", ImageBuilder.index(listOf(v6, v7, a64)))
        registry.put("arm32", ImageBuilder.index(listOf(v6, v7)))
        registry.put("amd-and-v7", ImageBuilder.index(listOf(ImageBuilder.image(amd64), v7)))

        // arm64 prefers arm64, else the highest 32-bit arm variant it runs
        images.resolve(registry.reference("all-arm"), arm64).manifestDigest shouldBe a64.digest
        images.resolve(registry.reference("arm32"), arm64).manifestDigest shouldBe v7.digest
        images.resolve(registry.reference("all-arm"), Platform("linux", "arm64", "v8")).manifestDigest shouldBe a64.digest
        // arm/v7 never takes arm64, prefers v7 over v6; arm/v6 cannot run v7
        images.resolve(registry.reference("all-arm"), armV7).manifestDigest shouldBe v7.digest
        images.resolve(registry.reference("all-arm"), Platform("linux", "arm")).manifestDigest shouldBe v7.digest
        images.resolve(registry.reference("all-arm"), armV6).manifestDigest shouldBe v6.digest
        shouldThrow<PlatformNotFoundException> { images.resolve(registry.reference("amd-and-v7"), armV6) } should {
            it.platform shouldBe armV6
            it.available.shouldContainExactly(amd64, armV7)
            it.message.shouldContain("linux/arm/v6").shouldContain("linux/amd64") shouldContain "linux/arm/v7"
        }
        // a strict matcher
        shouldThrow<PlatformNotFoundException> { images.resolve(registry.reference("arm32"), PlatformMatcher.onlyStrict(arm64)) }
    }

    @Test
    fun `a single manifest is checked against an explicit platform only`() {
        val image = ImageBuilder.image(Platform("linux", "s390x"))
        registry.put("single", image)

        // like docker pull without --platform: any platform
        val resolved = images.resolve(registry.reference("single"))
        resolved.platform shouldBe Platform("linux", "s390x")
        resolved.index.shouldBeNull()
        resolved.digest shouldBe image.digest
        shouldThrow<PlatformNotFoundException> {
            images.resolve(registry.reference("single"), amd64)
        }.available.shouldContainExactly(Platform("linux", "s390x"))
        images.resolveAll(registry.reference("single")).single().manifestDigest shouldBe image.digest
        images.config(registry.reference("single")).parsed.architecture shouldBe "s390x"
    }

    @Test
    fun `resolve of the current platform`() {
        val index = ImageBuilder.index(listOf(ImageBuilder.image(Platform.current()), ImageBuilder.image(Platform("plan9", "386"))))
        registry.put("current", index)

        images.resolve(registry.reference("current")).platform shouldBe Platform.current()
        images.config(registry.reference("current"), PlatformMatcher.current()).parsed.os shouldBe Platform.current().os
    }

    @Test
    fun `exists and manifestDigest use HEAD and fall back to GET`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")

        images.exists(registry.reference("app:v1")).shouldBeTrue()
        images.exists(registry.reference("app:v2")).shouldBeFalse()
        images.manifestDigest(registry.reference("app:v1")) shouldBe image.digest
        registry.server.requests.filter { it.method == "GET" && "/manifests/" in it.path }.shouldBeEmpty()
        shouldThrow<NotFoundException> { images.manifestDigest(registry.reference("app:v2")) }

        registry.sendDigest = false
        images.manifestDigest(registry.reference("app:v1")) shouldBe image.digest
    }

    @Test
    fun `resolve of a missing reference is not found`() {
        shouldThrow<NotFoundException> { images.resolve(registry.reference("missing:v1")) }
    }

    @Test
    fun `deleteManifest resolves the tag`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        registry.server.handler.let { original ->
            registry.server.handler = { exchange ->
                if (exchange.requestMethod == "DELETE" && exchange.requestURI.path == "/v2/app/manifests/${image.digest}") {
                    registry.manifests("app").remove("v1")
                    exchange.sendResponseHeaders(202, -1)
                } else {
                    original(exchange)
                }
            }
        }

        images.deleteManifest(registry.reference("app:v1"))

        images.exists(registry.reference("app:v1")).shouldBeFalse()
    }

    /** The test image of [digest] within [image], with its index descriptor. */
    private fun sub(image: TestImage, digest: Digest): TestImage {
        val descriptor: Descriptor = ImageIndex.parse(image.manifestBytes()).manifests.first { it.digest == digest }
        return TestImage(descriptor, image.manifests.filterKeys { it == digest }, image.blobs)
    }
}
