package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** Resolve, pull, push and copy against real registries: auth {anonymous, basic, token} x {registry:2, registry:3, zot}. */
@Tag("integration")
@Timeout(180)
class ImageOperationsIntegrationTest {
    @BeforeEach
    fun registriesRunning() = IntegrationRegistries.assumeAvailable()

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val armV7 = Platform("linux", "arm", "v7")

    private fun kinds(events: List<ProgressEvent>) = events.filter { it.kind != ProgressEvent.Kind.STARTED && it.kind != ProgressEvent.Kind.PROGRESS }.map { it.kind }.toSet()

    private fun blob(layout: Path, digest: Digest): ByteArray = Files.readAllBytes(layout.resolve("blobs/sha256/${digest.hex}"))

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `push, resolve, pull and copy a multi-platform image`(target: Target, @TempDir dir: Path) {
        target.client().use { client ->
            val images = client.images()
            val image = ImageBuilder.multiPlatform()
            val repository = target.repository("multi")
            val reference = repository.withTag("v1")
            val events = CopyOnWriteArrayList<ProgressEvent>()

            val pushed = images.push(reference, image.writeLayout(dir.resolve("source")), PushOptions.builder().progress { events += it }.build())

            assertThat(pushed.digest).isEqualTo(image.digest)
            assertThat(kinds(events)).containsExactly(ProgressEvent.Kind.COMPLETED)
            assertThat(images.exists(reference)).isTrue()
            assertThat(images.manifestDigest(reference)).isEqualTo(image.digest)
            assertThat(client.manifest(reference).bytes()).isEqualTo(image.manifestBytes())

            // resolve
            val arm = images.resolve(reference, arm64)
            val expectedArm = ImageIndex.parse(image.manifestBytes()).manifests.first { it.platform == arm64 }
            assertThat(arm.manifestDigest).isEqualTo(expectedArm.digest)
            assertThat(arm.indexDigest).isEqualTo(image.digest)
            assertThat(arm.config.parsed.architecture).isEqualTo("arm64")
            assertThat(images.resolveAll(reference).map { it.platform }).containsExactly(amd64, arm64, armV7)
            assertThat(images.config(reference, armV7).parsed.variant).isEqualTo("v7")

            // pull everything, then one platform
            val layout = dir.resolve("pulled")
            val all = images.pull(reference, layout, PullOptions.builder().platforms(PlatformFilter.all()).build())
            assertThat(all.digest).isEqualTo(image.digest)
            (image.blobs + image.manifests.mapValues { it.value.second }).forEach { (digest, bytes) -> assertThat(blob(layout, digest)).isEqualTo(bytes) }
            val v7 = images.pull(reference, dir.resolve("v7"), PullOptions.builder().platforms(PlatformFilter.single(armV7)).build())
            assertThat(v7.root.platform).isEqualTo(armV7)
            assertThat(blob(dir.resolve("v7"), v7.digest)).isEqualTo(image.manifestBytes(v7.digest))

            // copy within the registry mounts every blob and keeps the digest
            events.clear()
            val copy = target.repository("multi-copy").withTag("v1")
            val copied = images.copy(reference, copy, CopyOptions.builder().progress { events += it }.build())
            assertThat(copied.digest).isEqualTo(image.digest)
            assertThat(kinds(events)).containsExactly(ProgressEvent.Kind.MOUNTED)
            assertThat(images.manifestDigest(copy)).isEqualTo(image.digest)

            // a subset is a new index
            val subset = images.copy(reference, copy.withTag("subset"), CopyOptions.builder().platforms(PlatformFilter.matching(amd64, arm64)).build())
            assertThat(subset.digest).isNotEqualTo(image.digest)
            val index = ImageIndex.parse(client.manifest(copy.withTag("subset")).bytes())
            assertThat(index.manifests.mapNotNull { it.platform }).containsExactly(amd64, arm64, Platform("unknown", "unknown"), Platform("unknown", "unknown"))
            assertThat(images.resolve(copy.withTag("subset"), arm64).manifestDigest).isEqualTo(expectedArm.digest)

            // pushing again finds everything
            events.clear()
            images.push(reference, ImageSource.ociLayout(layout), PushOptions.builder().progress { events += it }.build())
            assertThat(kinds(events)).containsExactly(ProgressEvent.Kind.EXISTED)
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `Docker manifest lists and mounts from a hint`(target: Target, @TempDir dir: Path) {
        target.client().use { client ->
            val images = client.images()
            val image = ImageBuilder.multiPlatform(docker = true, attestations = false)
            val first = target.repository("docker").withTag("v1")
            image.push(client, first)

            val resolved = images.resolve(first, amd64)
            assertThat(resolved.manifest.mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST)
            assertThat(resolved.index!!.mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST_LIST)
            val pulled = images.pull(first, dir, PullOptions.builder().platforms(PlatformFilter.all()).build())
            assertThat(pulled.root.mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST_LIST)

            val events = CopyOnWriteArrayList<ProgressEvent>()
            val second = target.repository("docker").withTag("v1")
            images.push(second, dir, PushOptions.builder().mountFrom(first.repositoryRef).progress { events += it }.build())
            assertThat(kinds(events)).containsExactly(ProgressEvent.Kind.MOUNTED)
            assertThat(client.manifest(second).bytes()).isEqualTo(image.manifestBytes())
        }
    }

    @Test
    fun `copy across registries with different credentials`() {
        val source = Target.REGISTRY2_BASIC
        val destination = Target.ZOT_TOKEN
        val image = ImageBuilder.multiPlatform()
        val sourceRef = source.repository("cross").withTag("v1")
        source.client().use { image.push(it, sourceRef) }

        // a reader for the source, an admin for the destination
        RegistryClient.builder().credentials(source.reader()).build().use { reader ->
            destination.client().use { writer ->
                val events = CopyOnWriteArrayList<ProgressEvent>()
                val target = destination.repository("cross").withTag("v1")

                val copied = reader.images().copy(sourceRef, target, CopyOptions.builder().destination(writer).progress { events += it }.build())

                assertThat(copied.digest).isEqualTo(image.digest)
                assertThat(kinds(events)).containsExactly(ProgressEvent.Kind.COMPLETED)
                assertThat(copied.transferredBytes).isEqualTo(image.blobs.values.sumOf { it.size.toLong() })
                assertThat(writer.manifest(target).bytes()).isEqualTo(image.manifestBytes())
                image.blobs.keys.forEach { assertThat(writer.headBlob(target.repositoryRef, it)).isNotNull() }
            }
        }

        // one client with credentials per registry
        val credentials = CredentialProvider.of(
            mapOf(
                source.registry to Credentials.Basic(IntegrationRegistries.READER, IntegrationRegistries.READER_PASSWORD),
                destination.registry to Credentials.Basic(IntegrationRegistries.USER, IntegrationRegistries.PASSWORD),
            ),
        )
        RegistryClient.builder().credentials(credentials).build().use { client ->
            val target = destination.repository("cross-single").withTag("arm")
            val copied = client.images().copy(sourceRef, target, CopyOptions.builder().platforms(PlatformFilter.single(arm64)).build())
            assertThat(copied.root.platform).isEqualTo(arm64)
            assertThat(client.images().resolve(target).platform).isEqualTo(arm64)
        }
    }

    @Test
    fun `copy with referrers from a registry without referrers API to one with`() {
        val source = Target.REGISTRY2_ANONYMOUS
        val destination = Target.ZOT_ANONYMOUS
        RegistryClient.builder().build().use { client ->
            val image = ImageBuilder.multiPlatform(attestations = false)
            val sourceRepo = source.repository("referrers")
            image.push(client, sourceRepo.withTag("v1"))
            val signature = ImageBuilder.artifact(image.root, "application/vnd.example.signature")
            // registry:2 has no referrers API: the push maintains the referrers tag
            client.images().push(sourceRepo.withDigest(signature.digest), signature.source())
            assertThat(client.headManifest(sourceRepo.withTag("sha256-${image.digest.hex}"))).isNotNull()
            assertThat(client.referrers(sourceRepo, image.digest).map { it.digest }).containsExactly(signature.digest)

            val target = destination.repository("referrers").withTag("v1")
            client.images().copy(sourceRepo.withTag("v1"), target, CopyOptions.builder().referrers(true).build())

            val referrers = client.referrers(target.repositoryRef, image.digest)
            assertThat(referrers.map { it.digest }).containsExactly(signature.digest)
            assertThat(referrers.single().artifactType).isEqualTo("application/vnd.example.signature")
            // zot has the referrers API, so no referrers tag was needed
            assertThat(client.headManifest(target.repositoryRef.withTag("sha256-${image.digest.hex}"))).isNull()
        }
    }

    @Test
    fun `pull into an existing layout adds the image`(@TempDir dir: Path) {
        val target = Target.REGISTRY3_ANONYMOUS
        target.client().use { client ->
            val first = ImageBuilder.image(amd64)
            val second = ImageBuilder.image(arm64)
            val a = target.repository("layout").withTag("a")
            val b = target.repository("layout").withTag("b")
            first.push(client, a)
            second.push(client, b)

            client.images().pull(a, dir)
            client.images().pull(b, dir, PullOptions.builder().platforms(PlatformFilter.single(arm64)).build())

            val entries = ImageIndex.parse(Files.readAllBytes(dir.resolve("index.json"))).manifests
            assertThat(entries.map { it.annotations[Annotations.REF_NAME] }).containsExactly("a", "b")
            assertThat(entries.map { it.digest }).containsExactly(first.digest, second.digest)
            // and back from the layout by name
            val c = target.repository("layout").withTag("c")
            assertThat(client.images().push(c, ImageSource.ociLayout(dir, "b")).digest).isEqualTo(second.digest)
            assertThat(client.images().push(c, ImageSource.ociLayout(dir, ImageReference(a.registry, a.repository, a.tag).toString())).digest)
                .isEqualTo(first.digest)
        }
    }

    companion object {
        @JvmStatic
        fun targets(): List<Target> = Target.entries
    }
}
