package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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
            image.manifests.keys.filter { it != image.digest }.map { digest -> sub(image, digest) }.sortedBy { if (it.root.platform?.os == "unknown") 0 else 1 },
        )
        registry.put("first", withAttestationsFirst)

        for (repo in listOf("app", "first")) {
            val resolved = images.resolve(registry.reference(repo), arm64)
            assertThat(resolved.platform).isEqualTo(arm64)
            assertThat(resolved.manifest.mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
            assertThat(resolved.config.parsed.architecture).isEqualTo("arm64")
            assertThat(resolved.indexDigest).isEqualTo(registry.manifest(repo, "latest")!!.second.let(Digest::of))
            assertThat(resolved.digest).isEqualTo(resolved.indexDigest)
            assertThat(resolved.imageManifest.layers).hasSize(2)
            assertThat(resolved.descriptor.platform).isEqualTo(arm64)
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

        assertThat(resolved.manifestDigest).isEqualTo(arm.digest)
        assertThat(resolved.indexDigest).isEqualTo(outer.digest)
        assertThat(images.resolveAll(registry.reference("nested")).map { it.platform }).containsExactly(amd64, arm64)
    }

    @Test
    fun `index entries without platform get the platform of their config`() {
        val index = ImageBuilder.index(listOf(ImageBuilder.image(amd64), ImageBuilder.image(arm64), ImageBuilder.image(armV7)), withPlatforms = false)
        registry.put("noplatform", index)

        assertThat(images.resolve(registry.reference("noplatform"), armV7).config.parsed.variant).isEqualTo("v7")
        assertThat(images.resolve(registry.reference("noplatform"), arm64).platform).isEqualTo(arm64)
        assertThat(images.resolveAll(registry.reference("noplatform")).map { it.platform }).containsExactly(amd64, arm64, armV7)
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
        for ((name, root) in variants) {
            val marked = TestImage(root, attestation.manifests, attestation.blobs)
            // the attestation comes first, it must never be chosen
            registry.put(name, ImageBuilder.index(listOf(marked, amd, arm)))

            assertThat(images.resolveAll(registry.reference(name)).map { it.platform }).describedAs(name).containsExactly(amd64, arm64)
            assertThat(images.resolve(registry.reference(name), amd64).manifestDigest).describedAs(name).isEqualTo(amd.digest)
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
        assertThat(images.resolve(registry.reference("all-arm"), arm64).manifestDigest).isEqualTo(a64.digest)
        assertThat(images.resolve(registry.reference("arm32"), arm64).manifestDigest).isEqualTo(v7.digest)
        assertThat(images.resolve(registry.reference("all-arm"), Platform("linux", "arm64", "v8")).manifestDigest).isEqualTo(a64.digest)
        // arm/v7 never takes arm64, prefers v7 over v6; arm/v6 cannot run v7
        assertThat(images.resolve(registry.reference("all-arm"), armV7).manifestDigest).isEqualTo(v7.digest)
        assertThat(images.resolve(registry.reference("all-arm"), Platform("linux", "arm")).manifestDigest).isEqualTo(v7.digest)
        assertThat(images.resolve(registry.reference("all-arm"), armV6).manifestDigest).isEqualTo(v6.digest)
        assertThatThrownBy { images.resolve(registry.reference("amd-and-v7"), armV6) }
            .isInstanceOfSatisfying(PlatformNotFoundException::class.java) {
                assertThat(it.platform).isEqualTo(armV6)
                assertThat(it.available).containsExactly(amd64, armV7)
                assertThat(it.message).contains("linux/arm/v6", "linux/amd64", "linux/arm/v7")
            }
        // a strict matcher
        assertThatThrownBy { images.resolve(registry.reference("arm32"), PlatformMatcher.onlyStrict(arm64)) }
            .isInstanceOf(PlatformNotFoundException::class.java)
    }

    @Test
    fun `a single manifest is checked against an explicit platform only`() {
        val image = ImageBuilder.image(Platform("linux", "s390x"))
        registry.put("single", image)

        // like docker pull without --platform: any platform
        val resolved = images.resolve(registry.reference("single"))
        assertThat(resolved.platform).isEqualTo(Platform("linux", "s390x"))
        assertThat(resolved.index).isNull()
        assertThat(resolved.digest).isEqualTo(image.digest)
        assertThatThrownBy { images.resolve(registry.reference("single"), amd64) }
            .isInstanceOfSatisfying(PlatformNotFoundException::class.java) { assertThat(it.available).containsExactly(Platform("linux", "s390x")) }
        assertThat(images.resolveAll(registry.reference("single")).single().manifestDigest).isEqualTo(image.digest)
        assertThat(images.config(registry.reference("single")).parsed.architecture).isEqualTo("s390x")
    }

    @Test
    fun `resolve of the current platform`() {
        val index = ImageBuilder.index(listOf(ImageBuilder.image(Platform.current()), ImageBuilder.image(Platform("plan9", "386"))))
        registry.put("current", index)

        assertThat(images.resolve(registry.reference("current").toString()).platform).isEqualTo(Platform.current())
        assertThat(images.config(registry.reference("current"), PlatformMatcher.current()).parsed.os).isEqualTo(Platform.current().os)
    }

    @Test
    fun `exists and manifestDigest use HEAD and fall back to GET`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")

        assertThat(images.exists(registry.reference("app:v1"))).isTrue()
        assertThat(images.exists(registry.reference("app:v2"))).isFalse()
        assertThat(images.manifestDigest(registry.reference("app:v1"))).isEqualTo(image.digest)
        assertThat(registry.server.requests.filter { it.method == "GET" && "/manifests/" in it.path }).isEmpty()
        assertThatThrownBy { images.manifestDigest(registry.reference("app:v2")) }.isInstanceOf(NotFoundException::class.java)

        registry.sendDigest = false
        assertThat(images.manifestDigest(registry.reference("app:v1").toString())).isEqualTo(image.digest)
    }

    @Test
    fun `resolve of a missing reference is not found`() {
        assertThatThrownBy { images.resolve(registry.reference("missing:v1")) }.isInstanceOf(NotFoundException::class.java)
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

        assertThat(images.exists(registry.reference("app:v1"))).isFalse()
    }

    /** The test image of [digest] within [image], with its index descriptor. */
    private fun sub(image: TestImage, digest: Digest): TestImage {
        val descriptor: Descriptor = de.cmdjulian.kirc.model.ImageIndex.parse(image.manifestBytes()).manifests.first { it.digest == digest }
        return TestImage(descriptor, image.manifests.filterKeys { it == digest }, image.blobs)
    }
}
