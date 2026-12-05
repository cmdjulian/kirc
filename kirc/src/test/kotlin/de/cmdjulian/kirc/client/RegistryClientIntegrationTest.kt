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
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.RequestBody
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeSingleton
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContainAnyOf
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import org.junit.jupiter.api.Tag as JUnitTag

/** The low-level client against real registries: auth {anonymous, basic, token} x {registry:2, registry:3, zot}. */
@JUnitTag("integration")
@Timeout(120)
class RegistryClientIntegrationTest {
    @BeforeEach
    fun registriesRunning() = IntegrationRegistries.assumeAvailable()

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun ping(target: Target) {
        target.client().use { client ->
            val result = client.ping(target.registry)

            result.endpoint.scheme shouldBe "http"
            when (target.auth) {
                Auth.ANONYMOUS -> result.statusCode shouldBe 200
                Auth.BASIC -> result.authSchemes.shouldContainExactly("basic")
                Auth.TOKEN -> result.authSchemes.shouldContainExactly("bearer")
            }
            if (target.auth != Auth.ANONYMOUS) result.requiresAuthentication.shouldBeTrue()
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `manifest put, head, get and delete`(target: Target) {
        target.client().use { client ->
            val repository = target.repository("manifest")
            val image = pushImage(client, repository, "v1")

            image.pushed.digest shouldBe Digest.of(image.bytes)
            (val digest, val mediaType, val size) = client.headManifest(repository.withTag(Tag("v1")))!!
            digest shouldBe image.pushed.digest
            mediaType shouldBe MediaTypes.OCI_MANIFEST
            size shouldBe image.bytes.size.toLong()

            val byTag = client.manifest(repository.withTag(Tag("v1")))
            val byDigest = client.manifest(repository.withDigest(image.pushed.digest))
            byTag.bytes() shouldBe image.bytes
            byDigest.bytes() shouldBe image.bytes
            byDigest.mediaType shouldBe MediaTypes.OCI_MANIFEST
            byDigest.parsed shouldBe image.manifest

            // the same bytes by digest, then a Docker manifest list referring to it
            client.putManifest(repository.withDigest(image.pushed.digest), byDigest).digest shouldBe image.pushed.digest
            val list = ImageIndex(
                MediaTypes.DOCKER_MANIFEST_LIST,
                listOf(
                    image.pushed.toDescriptor().copy(
                        mediaType = MediaTypes.OCI_MANIFEST,
                        platform = Platform("linux", "amd64"),
                    ),
                ),
            ).encode()
            val pushedList = client.putManifest(repository.withTag(Tag("list")), list, MediaTypes.DOCKER_MANIFEST_LIST)
            client.manifest(repository.withTag(Tag("list"))).mediaType shouldBe MediaTypes.DOCKER_MANIFEST_LIST

            client.deleteManifest(repository.withTag(Tag("list")))
            client.headManifest(repository.withDigest(pushedList.digest)).shouldBeNull()
            client.deleteManifest(repository.withTag(Tag("v1")))
            client.headManifest(repository.withTag(Tag("v1"))).shouldBeNull()
            shouldThrow<NotFoundException> { client.manifest(repository.withDigest(image.pushed.digest)) }
            shouldThrow<NotFoundException> { client.deleteManifest(repository.withTag(Tag("v1"))) }
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `tags with pagination`(target: Target) {
        target.client().use { client ->
            val repository = target.repository("tags")
            val image = pushImage(client, repository, "a")
            listOf("b", "c", "d", "e").forEach { client.putManifest(repository.withTag(Tag(it)), image.bytes, MediaTypes.OCI_MANIFEST) }

            // registry:2 does not sort its tags
            client.tags(repository).shouldContainExactlyInAnyOrder("a", "b", "c", "d", "e")
            val pages = ArrayList<List<String>>()
            var page = client.tagPage(repository, 2)
            pages += page.items
            while (page.hasMore) {
                page = client.tagPage(repository, 2, page.last)
                pages += page.items
            }
            pages.flatten().shouldContainExactlyInAnyOrder("a", "b", "c", "d", "e")
            // registry:2 ignores n for tags (paginated since distribution v3)
            if (target.kind != Kind.REGISTRY2) pages.map { it.size }.shouldContainExactly(2, 2, 1)
            shouldThrow<NotFoundException> { client.tags(target.repository("missing")) }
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
            all.shouldContainAll(first.repository.path, second.repository.path)
            val page = client.catalogPage(target.registry, 1)
            page.items shouldHaveSize 1
            page.hasMore.shouldBeTrue()
            val next = client.catalogPage(target.registry, 1, page.last)
            next.items.shouldHaveSize(1) shouldNotContainAnyOf page.items
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `monolithic, streamed and chunked uploads`(target: Target, @TempDir dir: Path) {
        target.client().use { client ->
            val repository = target.repository("upload")

            val small = Random.nextBytes(1000)
            val opened = client.uploadMonolithic(repository, Digest.of(small), RequestBody.Bytes(small))
            // zot stores the blob of a single POST, the distribution registries open a session instead
            if (target.kind == Kind.ZOT) opened.shouldBeNull() else opened.shouldNotBeNull()
            opened?.let { client.completeUpload(it, Digest.of(small), RequestBody.Bytes(small)) }
            readBlob(client, repository, Digest.of(small)) shouldBe small

            val large = Random.nextBytes(3 * 1024 * 1024 + 17)
            val file = Files.write(dir.resolve("blob"), large)
            val streamed = client.pushBlob(repository, BlobSource.of(file))
            streamed.outcome shouldBe PushedBlob.Outcome.UPLOADED
            streamed.digest shouldBe Digest.of(large)
            streamed.size shouldBe large.size.toLong()
            client.headBlob(repository, streamed.digest)!!.size shouldBe large.size.toLong()
            client.pushBlob(repository, BlobSource.of(file, streamed.digest)).outcome shouldBe PushedBlob.Outcome.EXISTED

            // unknown size: chunked transfer encoding
            val unknownSize = Random.nextBytes(200_000)
            val pushed = client.pushBlob(repository, BlobSource.of { ByteArrayInputStream(unknownSize) })
            pushed.digest shouldBe Digest.of(unknownSize)
            readBlob(client, repository, pushed.digest) shouldBe unknownSize

            // chunks by hand
            val chunked = Random.nextBytes(250_000)
            var session = client.startUpload(repository)
            for (start in chunked.indices step 100_000) {
                val end = minOf(start + 100_000, chunked.size)
                session = client.uploadChunk(session, RequestBody.Bytes(chunked.copyOfRange(start, end)))
                session.offset shouldBe end.toLong()
            }
            client.uploadStatus(session).offset shouldBe chunked.size.toLong()
            client.completeUpload(session, Digest.of(chunked))
            readBlob(client, repository, Digest.of(chunked)) shouldBe chunked

            // chunks by pushBlob
            target.client { chunkSize(64 * 1024) }.use { chunkingClient ->
                val content = Random.nextBytes(300_000)
                val result = chunkingClient.pushBlob(repository, BlobSource.of(Files.write(dir.resolve("chunked"), content)))
                result.digest shouldBe Digest.of(content)
                readBlob(client, repository, result.digest) shouldBe content
            }

            // cancelled session
            val cancelled = client.startUpload(repository)
            client.cancelUpload(cancelled)
            shouldThrow<NotFoundException> { client.uploadStatus(cancelled) }
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("targets")
    fun `blob download, range, sinks and delete`(target: Target, @TempDir dir: Path) {
        target.client().use { client ->
            val repository = target.repository("blob")
            val content = Random.nextBytes(1024 * 1024 + 3)
            val digest = client.pushBlob(repository, BlobSource.of(content)).digest

            client.blob(repository, digest).use { it.readAllBytes() shouldBe content }
            client.blob(repository, digest, dir.resolve("out")) shouldBe content.size.toLong()
            Files.readAllBytes(dir.resolve("out")) shouldBe content
            val out = ByteArrayOutputStream()
            client.blob(repository, digest, out)
            out.toByteArray() shouldBe content
            client.blob(repository, digest) { it.readNBytes(10) } shouldBe content.copyOf(10)
            client.blobRange(repository, digest, 1000).use { it.readAllBytes() shouldBe content.copyOfRange(1000, content.size) }
            client.blobRange(repository, digest, 10, 20).use { it.readAllBytes() shouldBe content.copyOfRange(10, 30) }

            val missing = Digest.of(Random.nextBytes(10))
            client.headBlob(repository, missing).shouldBeNull()
            shouldThrow<NotFoundException> { client.blob(repository, missing) }

            client.deleteBlob(repository, digest)
            client.headBlob(repository, digest).shouldBeNull()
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

            result.outcome shouldBe PushedBlob.Outcome.MOUNTED
            readBlob(client, to, Digest.of(content)) shouldBe content

            // a blob the source does not have: the registry opens an upload session instead
            val other = Random.nextBytes(100)
            val mount = client.mountBlob(to, Digest.of(other), from)
            mount.isMounted.shouldBeFalse()
            client.completeUpload(mount.session!!, Digest.of(other), RequestBody.Bytes(other))
            readBlob(client, to, Digest.of(other)) shouldBe other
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
                signature.subject shouldBe subject.pushed.digest
            } else {
                // no referrers API: maintain the fallback tag like a client must
                signature.subject.shouldBeNull()
                val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(signature.descriptor, sbom.descriptor)).encode()
                client.putManifest(repository.withTag(Tag("sha256-${subject.pushed.digest.hex}")), index, MediaTypes.OCI_INDEX)
            }

            client.referrers(repository, subject.pushed.digest).map { it.digest }
                .shouldContainExactlyInAnyOrder(signature.descriptor.digest, sbom.descriptor.digest)
            client.referrers(repository, subject.pushed.digest, "application/vnd.example.sbom")
                .shouldBeSingleton { it.digest shouldBe sbom.descriptor.digest }
            client.referrers(repository, Digest.of(Random.nextBytes(8))).shouldBeEmpty()
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @MethodSource("authenticatedTargets")
    fun `unauthorized and denied`(target: Target) {
        val repository = target.repository("denied")
        val image = target.client().use { pushImage(it, repository, "v1") }

        // anonymous: no push (and no pull, except public/* on the token service)
        target.client(CredentialProvider.anonymous()).use { client ->
            shouldThrow<UnauthorizedException> { client.startUpload(repository) }
            shouldThrow<UnauthorizedException> { client.manifest(repository.withTag(Tag("v1"))) }
        }
        // wrong password
        target.client(target.credentials(IntegrationRegistries.USER, "wrong")).use { client ->
            shouldThrow<UnauthorizedException> { client.manifest(repository.withTag(Tag("v1"))) }
        }
        // the reader may pull, but not push or delete; registry:2 and registry:3 with htpasswd have no permissions,
        // every user may do everything
        target.client(target.reader()).use { client ->
            client.manifest(repository.withTag(Tag("v1"))).bytes() shouldBe image.bytes
            if (target.kind == Kind.ZOT || target.auth == Auth.TOKEN) {
                // the token services leave out the actions the user may not do, so the registry answers 401
                // insufficient_scope; zot checks its access control after authentication and answers 403
                val denied = if (target == Target.ZOT_BASIC) DeniedException::class.java else UnauthorizedException::class.java
                shouldThrowAny {
                    client.pushBlob(repository, BlobSource.of(Random.nextBytes(10)))
                }.javaClass shouldBe denied
                shouldThrowAny { client.deleteManifest(repository.withTag(Tag("v1"))) }.javaClass shouldBe denied
            }
        }
        // anonymous pull of a public repository through the token service
        if (target.kind != Kind.ZOT && target.auth == Auth.TOKEN) {
            val public = RepositoryRef(target.registry, Repository(IntegrationRegistries.uniqueName("public").replace("it/", "public/")))
            val publicImage = target.client().use { pushImage(it, public, "v1") }
            target.client(CredentialProvider.anonymous()).use { client ->
                client.manifest(public.withTag(Tag("v1"))).bytes() shouldBe publicImage.bytes
                shouldThrow<UnauthorizedException> { client.catalog(target.registry) }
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
            val config =
                """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":["${Digest.of(Random.nextBytes(8))}"]}}"""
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
            return Image(manifest, bytes, client.putManifest(repository.withTag(Tag(tag)), bytes, MediaTypes.OCI_MANIFEST))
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
