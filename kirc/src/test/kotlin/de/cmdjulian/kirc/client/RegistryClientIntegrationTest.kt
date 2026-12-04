package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.client.IntegrationRegistries.Auth
import de.cmdjulian.kirc.client.IntegrationRegistries.Kind
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RequestBody
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

/** The low-level client against real registries: auth {anonymous, basic, token} x {registry:2, registry:3, zot}. */
@Tag("integration")
@Timeout(120)
class RegistryClientIntegrationTest {
    @BeforeEach
    fun registriesRunning() = IntegrationRegistries.assumeAvailable()

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun ping(target: Target) {
        target.client().use { client ->
            val result = client.ping(target.registry)

            assertThat(result.endpoint.scheme).isEqualTo("http")
            when (target.auth) {
                Auth.ANONYMOUS -> assertThat(result.statusCode).isEqualTo(200)
                Auth.BASIC -> assertThat(result.authSchemes).containsExactly("basic")
                Auth.TOKEN -> assertThat(result.authSchemes).containsExactly("bearer")
            }
            if (target.auth != Auth.ANONYMOUS) assertThat(result.requiresAuthentication).isTrue()
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `manifest put, head, get and delete`(target: Target) {
        target.client().use { client ->
            val repository = target.repository("manifest")
            val image = pushImage(client, repository, "v1")

            assertThat(image.pushed.digest).isEqualTo(Digest.of(image.bytes))
            val head = client.headManifest(repository.withTag("v1"))!!
            assertThat(head.digest).isEqualTo(image.pushed.digest)
            assertThat(head.mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
            assertThat(head.size).isEqualTo(image.bytes.size.toLong())

            val byTag = client.manifest(repository.withTag("v1"))
            val byDigest = client.manifest(repository.withDigest(image.pushed.digest))
            assertThat(byTag.bytes()).isEqualTo(image.bytes)
            assertThat(byDigest.bytes()).isEqualTo(image.bytes)
            assertThat(byDigest.mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
            assertThat(byDigest.parsed).isEqualTo(image.manifest)

            // the same bytes by digest, then a Docker manifest list referring to it
            assertThat(client.putManifest(repository.withDigest(image.pushed.digest), byDigest).digest).isEqualTo(image.pushed.digest)
            val list = ImageIndex(
                MediaTypes.DOCKER_MANIFEST_LIST,
                listOf(image.pushed.toDescriptor().copy(mediaType = MediaTypes.OCI_MANIFEST, platform = de.cmdjulian.kirc.model.Platform("linux", "amd64"))),
            ).encode()
            val pushedList = client.putManifest(repository.withTag("list"), list, MediaTypes.DOCKER_MANIFEST_LIST)
            assertThat(client.manifest(repository.withTag("list")).mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST_LIST)

            client.deleteManifest(repository.withTag("list"))
            assertThat(client.headManifest(repository.withDigest(pushedList.digest))).isNull()
            client.deleteManifest(repository.withTag("v1"))
            assertThat(client.headManifest(repository.withTag("v1"))).isNull()
            assertThatThrownBy { client.manifest(repository.withDigest(image.pushed.digest)) }.isInstanceOf(NotFoundException::class.java)
            assertThatThrownBy { client.deleteManifest(repository.withTag("v1")) }.isInstanceOf(NotFoundException::class.java)
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `tags with pagination`(target: Target) {
        target.client().use { client ->
            val repository = target.repository("tags")
            val image = pushImage(client, repository, "a")
            listOf("b", "c", "d", "e").forEach { client.putManifest(repository.withTag(it), image.bytes, MediaTypes.OCI_MANIFEST) }

            // registry:2 does not sort its tags
            assertThat(client.tags(repository)).containsExactlyInAnyOrder("a", "b", "c", "d", "e")
            val pages = ArrayList<List<String>>()
            var page = client.tagPage(repository, 2)
            pages += page.items
            while (page.hasMore) {
                page = client.tagPage(repository, 2, page.last)
                pages += page.items
            }
            assertThat(pages.flatten()).containsExactlyInAnyOrder("a", "b", "c", "d", "e")
            // registry:2 ignores n for tags (paginated since distribution v3)
            if (target.kind != Kind.REGISTRY2) assertThat(pages.map { it.size }).containsExactly(2, 2, 1)
            assertThatThrownBy { client.tags(target.repository("missing")) }.isInstanceOf(NotFoundException::class.java)
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun catalog(target: Target) {
        target.client().use { client ->
            val first = target.repository("catalog")
            val second = target.repository("catalog")
            pushImage(client, first, "v1")
            pushImage(client, second, "v1")

            val all = client.catalog(target.registry)
            assertThat(all).contains(first.repository.path, second.repository.path)
            val page = client.catalogPage(target.registry, 1)
            assertThat(page.items).hasSize(1)
            assertThat(page.hasMore).isTrue()
            val next = client.catalogPage(target.registry, 1, page.last)
            assertThat(next.items).hasSize(1).doesNotContainAnyElementsOf(page.items)
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `monolithic, streamed and chunked uploads`(target: Target, @org.junit.jupiter.api.io.TempDir dir: Path) {
        target.client().use { client ->
            val repository = target.repository("upload")

            val small = Random.nextBytes(1000)
            val opened = client.uploadMonolithic(repository, Digest.of(small), RequestBody.Bytes(small))
            // zot stores the blob of a single POST, the distribution registries open a session instead
            if (target.kind == Kind.ZOT) assertThat(opened).isNull() else assertThat(opened).isNotNull()
            opened?.let { client.completeUpload(it, Digest.of(small), RequestBody.Bytes(small)) }
            assertThat(readBlob(client, repository, Digest.of(small))).isEqualTo(small)

            val large = Random.nextBytes(3 * 1024 * 1024 + 17)
            val file = Files.write(dir.resolve("blob"), large)
            val streamed = client.pushBlob(repository, BlobSource.of(file))
            assertThat(streamed.outcome).isEqualTo(PushedBlob.Outcome.UPLOADED)
            assertThat(streamed.digest).isEqualTo(Digest.of(large))
            assertThat(streamed.size).isEqualTo(large.size.toLong())
            assertThat(client.headBlob(repository, streamed.digest)!!.size).isEqualTo(large.size.toLong())
            assertThat(client.pushBlob(repository, BlobSource.of(file, streamed.digest)).outcome).isEqualTo(PushedBlob.Outcome.EXISTED)

            // unknown size: chunked transfer encoding
            val unknownSize = Random.nextBytes(200_000)
            val pushed = client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(unknownSize) })
            assertThat(pushed.digest).isEqualTo(Digest.of(unknownSize))
            assertThat(readBlob(client, repository, pushed.digest)).isEqualTo(unknownSize)

            // chunks by hand
            val chunked = Random.nextBytes(250_000)
            var session = client.startUpload(repository)
            for (start in chunked.indices step 100_000) {
                val end = minOf(start + 100_000, chunked.size)
                session = client.uploadChunk(session, RequestBody.Bytes(chunked.copyOfRange(start, end)))
                assertThat(session.offset).isEqualTo(end.toLong())
            }
            assertThat(client.uploadStatus(session).offset).isEqualTo(chunked.size.toLong())
            client.completeUpload(session, Digest.of(chunked))
            assertThat(readBlob(client, repository, Digest.of(chunked))).isEqualTo(chunked)

            // chunks by pushBlob
            target.client { chunkSize(64 * 1024) }.use { chunkingClient ->
                val content = Random.nextBytes(300_000)
                val result = chunkingClient.pushBlob(repository, BlobSource.of(Files.write(dir.resolve("chunked"), content)))
                assertThat(result.digest).isEqualTo(Digest.of(content))
                assertThat(readBlob(client, repository, result.digest)).isEqualTo(content)
            }

            // cancelled session
            val cancelled = client.startUpload(repository)
            client.cancelUpload(cancelled)
            assertThatThrownBy { client.uploadStatus(cancelled) }.isInstanceOf(NotFoundException::class.java)
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `blob download, range, sinks and delete`(target: Target, @org.junit.jupiter.api.io.TempDir dir: Path) {
        target.client().use { client ->
            val repository = target.repository("blob")
            val content = Random.nextBytes(1024 * 1024 + 3)
            val digest = client.pushBlob(repository, BlobSource.of(content)).digest

            client.blob(repository, digest).use { assertThat(it.readAllBytes()).isEqualTo(content) }
            assertThat(client.blob(repository, digest, dir.resolve("out"))).isEqualTo(content.size.toLong())
            assertThat(Files.readAllBytes(dir.resolve("out"))).isEqualTo(content)
            val out = ByteArrayOutputStream()
            client.blob(repository, digest, out)
            assertThat(out.toByteArray()).isEqualTo(content)
            assertThat(client.blob(repository, digest, BlobReader { it.readNBytes(10) })).isEqualTo(content.copyOf(10))
            client.blobRange(repository, digest, 1000).use { assertThat(it.readAllBytes()).isEqualTo(content.copyOfRange(1000, content.size)) }
            client.blobRange(repository, digest, 10, 20).use { assertThat(it.readAllBytes()).isEqualTo(content.copyOfRange(10, 30)) }

            val missing = Digest.of(Random.nextBytes(10))
            assertThat(client.headBlob(repository, missing)).isNull()
            assertThatThrownBy { client.blob(repository, missing) }.isInstanceOf(NotFoundException::class.java)

            client.deleteBlob(repository, digest)
            assertThat(client.headBlob(repository, digest)).isNull()
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `mount across repositories`(target: Target) {
        target.client().use { client ->
            val from = target.repository("mount-from")
            val to = target.repository("mount-to")
            val content = Random.nextBytes(5000)
            client.pushBlob(from, BlobSource.of(content))

            val result = client.pushBlob(to, BlobSource.of(content), from)

            assertThat(result.outcome).isEqualTo(PushedBlob.Outcome.MOUNTED)
            assertThat(readBlob(client, to, Digest.of(content))).isEqualTo(content)

            // a blob the source does not have: the registry opens an upload session instead
            val other = Random.nextBytes(100)
            val mount = client.mountBlob(to, Digest.of(other), from)
            assertThat(mount.isMounted).isFalse()
            client.completeUpload(mount.session!!, Digest.of(other), RequestBody.Bytes(other))
            assertThat(readBlob(client, to, Digest.of(other))).isEqualTo(other)
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun referrers(target: Target) {
        target.client().use { client ->
            val repository = target.repository("referrers")
            val subject = pushImage(client, repository, "v1")
            val signature = artifact(client, repository, subject.pushed.toDescriptor(), "application/vnd.example.signature")
            val sbom = artifact(client, repository, subject.pushed.toDescriptor(), "application/vnd.example.sbom")

            if (target.kind == Kind.ZOT) {
                assertThat(signature.subject).isEqualTo(subject.pushed.digest)
            } else {
                // no referrers API: maintain the fallback tag like a client must
                assertThat(signature.subject).isNull()
                val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(signature.descriptor, sbom.descriptor)).encode()
                client.putManifest(repository.withTag("sha256-${subject.pushed.digest.hex}"), index, MediaTypes.OCI_INDEX)
            }

            assertThat(client.referrers(repository, subject.pushed.digest).map { it.digest })
                .containsExactlyInAnyOrder(signature.descriptor.digest, sbom.descriptor.digest)
            assertThat(client.referrers(repository, subject.pushed.digest, "application/vnd.example.sbom"))
                .singleElement().satisfies({ assertThat(it.digest).isEqualTo(sbom.descriptor.digest) })
            assertThat(client.referrers(repository, Digest.of(Random.nextBytes(8)))).isEmpty()
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("authenticatedTargets")
    fun `unauthorized and denied`(target: Target) {
        val repository = target.repository("denied")
        val image = target.client().use { pushImage(it, repository, "v1") }

        // anonymous: no push (and no pull, except public/* on the token service)
        target.client(CredentialProvider.anonymous()).use { client ->
            assertThatThrownBy { client.startUpload(repository) }.isInstanceOf(UnauthorizedException::class.java)
            assertThatThrownBy { client.manifest(repository.withTag("v1")) }.isInstanceOf(UnauthorizedException::class.java)
        }
        // wrong password
        target.client(target.credentials(IntegrationRegistries.USER, "wrong")).use { client ->
            assertThatThrownBy { client.manifest(repository.withTag("v1")) }.isInstanceOf(UnauthorizedException::class.java)
        }
        // the reader may pull, but not push or delete; registry:2 and registry:3 with htpasswd have no permissions,
        // every user may do everything
        target.client(target.reader()).use { client ->
            assertThat(client.manifest(repository.withTag("v1")).bytes()).isEqualTo(image.bytes)
            if (target.kind == Kind.ZOT || target.auth == Auth.TOKEN) {
                // the token services leave out the actions the user may not do, so the registry answers 401
                // insufficient_scope; zot checks its access control after authentication and answers 403
                val denied = if (target == Target.ZOT_BASIC) DeniedException::class.java else UnauthorizedException::class.java
                assertThatThrownBy { client.pushBlob(repository, BlobSource.of(Random.nextBytes(10))) }.isExactlyInstanceOf(denied)
                assertThatThrownBy { client.deleteManifest(repository.withTag("v1")) }.isExactlyInstanceOf(denied)
            }
        }
        // anonymous pull of a public repository through the token service
        if (target.kind != Kind.ZOT && target.auth == Auth.TOKEN) {
            val public = RepositoryRef(target.registry, Repository(IntegrationRegistries.uniqueName("public").replace("it/", "public/")))
            val publicImage = target.client().use { pushImage(it, public, "v1") }
            target.client(CredentialProvider.anonymous()).use { client ->
                assertThat(client.manifest(public.withTag("v1")).bytes()).isEqualTo(publicImage.bytes)
                assertThatThrownBy { client.catalog(target.registry) }.isInstanceOf(UnauthorizedException::class.java)
            }
        }
    }

    class Image(val manifest: ImageManifest, val bytes: ByteArray, val pushed: PushedManifest)

    class Artifact(val descriptor: Descriptor, val subject: Digest?)

    companion object {
        @JvmStatic
        fun targets(): List<Target> = Target.entries

        @JvmStatic
        fun authenticatedTargets(): List<Target> = Target.entries.filter { it.auth != Auth.ANONYMOUS }

        /** Pushes a small random image (OCI manifest, config, one layer) to [tag]. */
        fun pushImage(client: RegistryClient, repository: RepositoryRef, tag: String): Image {
            val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":["${Digest.of(Random.nextBytes(8))}"]}}"""
                .encodeToByteArray()
            val layer = Random.nextBytes(2048)
            client.pushBlob(repository, BlobSource.of(config))
            client.pushBlob(repository, BlobSource.of(layer))
            val manifest = ImageManifest(
                MediaTypes.OCI_MANIFEST,
                Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
                listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(layer), layer.size.toLong())),
            )
            val bytes = manifest.encode()
            return Image(manifest, bytes, client.putManifest(repository.withTag(tag), bytes, MediaTypes.OCI_MANIFEST))
        }

        /** Pushes an artifact manifest of [artifactType] referring to [subject], by digest. */
        fun artifact(client: RegistryClient, repository: RepositoryRef, subject: Descriptor, artifactType: String): Artifact {
            client.pushBlob(repository, BlobSource.of("{}".encodeToByteArray()))
            val payload = Random.nextBytes(64)
            client.pushBlob(repository, BlobSource.of(payload))
            val manifest = ImageManifest(
                mediaType = MediaTypes.OCI_MANIFEST,
                artifactType = artifactType,
                config = Descriptor.EMPTY.copy(data = null),
                layers = listOf(Descriptor("application/octet-stream", Digest.of(payload), payload.size.toLong())),
                subject = subject,
            ).encode()
            val pushed = client.putManifest(repository.withDigest(Digest.of(manifest)), manifest, MediaTypes.OCI_MANIFEST)
            return Artifact(pushed.toDescriptor().copy(artifactType = artifactType), pushed.subject)
        }

        fun readBlob(client: RegistryClient, repository: RepositoryRef, digest: Digest): ByteArray =
            client.blob(repository, digest).use { it.readAllBytes() }
    }
}
