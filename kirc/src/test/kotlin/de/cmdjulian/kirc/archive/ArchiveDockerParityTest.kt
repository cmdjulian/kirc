package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.DockerImageStore
import de.cmdjulian.kirc.image.DockerParityEnvironment
import de.cmdjulian.kirc.image.DockerParityEnvironment.BUILDKIT
import de.cmdjulian.kirc.image.DockerParityEnvironment.BUSYBOX
import de.cmdjulian.kirc.image.DockerParityEnvironment.BUSYBOX_TAG
import de.cmdjulian.kirc.image.DockerParityEnvironment.REGISTRY
import de.cmdjulian.kirc.image.DockerParityEnvironment.unique
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RelativeReference
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedClass
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Docker parity of archives: `docker save` output is imported by kirc, kirc's exports are loaded by `docker load`, and
 * zstd images go both ways. Runs on the JVM for both image stores of Docker ([DockerImageStore]), with Docker, buildx,
 * crane, zstd and the registry in containers pinned by digest ([DockerParityEnvironment]), based on `busybox:1.37.0`
 * from Docker Hub (pinned by digest).
 *
 * What `docker save` writes depends on the image store of the daemon:
 * - containerd image store: the blobs as pulled (compressed layers, original manifests), and the index of a
 *   multi-platform image with only the platforms that were pulled (containerd's `WithSkipMissing`). kirc pushes the
 *   blobs as they are and, like `docker push`, only the platform the archive has, so the digest equals what
 *   `docker push` of the same image gives.
 * - graphdriver (overlay2, the default before Docker 29 on upgraded hosts): uncompressed layers (Docker 25+ in an OCI
 *   layout with `…layer.v1.tar` layers). `docker push` does not compress them again but reuses the compressed blobs
 *   it pulled, which a `docker save` archive does not contain, so no tool can reproduce its digest from the archive.
 *   kirc compresses them deterministically: the config (the image ID) and the diff ids equal Docker's, the manifest
 *   digest is the same for every compression of the archive, and Docker pulls and runs the image.
 */
@Tag("docker-parity")
@Tag("integration")
@Timeout(600)
@ParameterizedClass(name = "{0}")
@EnumSource(DockerImageStore::class)
class ArchiveDockerParityTest(private val store: DockerImageStore) {
    private val dockerd by lazy { DockerParityEnvironment.daemon(store) }
    private val client by lazy { DockerParityEnvironment.client }
    private val base: ImageReference by lazy { bases.computeIfAbsent(store) { pushBase(dockerd) } }
    private val containerdStore = store == DockerImageStore.CONTAINERD

    private companion object {
        /** A runnable image per image store that prints `kirc`, built and pushed by docker once. */
        val bases = ConcurrentHashMap<DockerImageStore, ImageReference>()

        fun pushBase(dockerd: DockerParityEnvironment.DockerDaemon): ImageReference {
            val base = ImageReference.parse("$REGISTRY/parity/archive-base:${unique()}")
            val built = dockerd.build(base.toString(), "FROM $BUSYBOX\nRUN echo kirc > /kirc.txt\nCMD [\"cat\", \"/kirc.txt\"]\n")
            check(built.exit == 0) { "cannot build the base image: ${built.error}${built.output}" }
            dockerd.docker("push", base.toString())
            return base
        }
    }

    @BeforeEach
    fun available() = DockerParityEnvironment.assumeAvailable()

    private fun imageId(reference: String): String = docker("image", "inspect", "--format", "{{.Id}}", reference).trim()

    @Test
    fun `docker save of a pulled multi-platform image is imported like docker push`(@TempDir dir: Path) {
        // busybox was pulled from Docker Hub for this machine's platform only (by digest, then tagged BUSYBOX_TAG)
        val tagged = "$REGISTRY/parity/busybox:${unique()}"
        docker("tag", BUSYBOX_TAG, tagged)
        docker("push", tagged)
        val pushedByDocker = Digest.parse(crane("digest", tagged).trim())
        val dockerConfig = client.images().resolve(ImageReference.parse(tagged)).config.digest

        val saved = save(BUSYBOX_TAG, dir.resolve("busybox.tar"))
        val reference = ImageReference.parse("$REGISTRY/parity/busybox-import:${unique()}")
        val pushed = ImageArchive.open(saved).use { archive ->
            archive.repoTags() shouldContain BUSYBOX_TAG
            archive.metadata().configDigest shouldBe dockerConfig
            client.images().push(reference, archive.source())
        }
        crane("digest", reference.toString()).trim() shouldBe pushed.digest.toString()
        withClue("config = image ID") { client.images().resolve(reference).config.digest shouldBe dockerConfig }
        if (containerdStore) withClue("containerd store: the pulled platform as pulled") { pushed.digest shouldBe pushedByDocker }
        docker("pull", reference.toString())
        docker("run", "--rm", reference.toString(), "echo", "kirc").trim() shouldBe "kirc"
    }

    @Test
    fun `docker save as tar, tar gz and tar zst is imported by kirc like docker push`(@TempDir dir: Path) {
        val pushedByDocker = Digest.parse(crane("digest", base.toString()).trim())
        val saved = save(base.toString(), dir.resolve("saved.tar"))
        val files = listOf(
            saved,
            Files.write(dir.resolve("saved.tar.gz"), ArchiveBuilder.compress(Files.readAllBytes(saved), Compression.GZIP)),
            // docker save | zstd
            DockerParityEnvironment.zstd(saved),
        )
        // with the containerd image store, docker build and push give an index with the image and its attestation
        val dockerManifest = client.images().resolve(base).imageManifest
        val digests = files.map { file ->
            val reference = ImageReference.parse("$REGISTRY/parity/archive-import:${unique()}")
            val pushed = ImageArchive.open(file).use { archive ->
                archive.repoTags().shouldContainExactly(base.familiarString)
                val metadata = archive.metadata()
                metadata.configDigest shouldBe dockerManifest.config.digest
                client.images().push(reference, archive.source())
            }
            crane("digest", reference.toString()).trim() shouldBe pushed.digest.toString()
            val manifest = client.images().resolve(reference).imageManifest
            withClue("config = image ID") { manifest.config.digest shouldBe dockerManifest.config.digest }
            if (containerdStore) withClue("containerd store: blobs as pulled") { pushed.digest shouldBe pushedByDocker }

            docker("pull", reference.toString())
            docker("run", "--rm", reference.toString()).trim() shouldBe "kirc"
            pushed.digest
        }
        // whatever the compression of the archive, the same image
        digests.toSet() shouldHaveSize 1
    }

    /**
     * Docker 25+ and legacy archives load into both image stores, gzip or zstd compressed or not; a plain OCI layout
     * only into the containerd image store.
     */
    @Test
    fun `kirc exports are loaded by docker with the same image ID`(@TempDir dir: Path) {
        val manifest = client.images().resolve(base).imageManifest
        for (format in ArchiveFormat.entries) {
            for (compression in Compression.entries) {
                val name = "$REGISTRY/parity/archive-export:${format.name.lowercase()}-${compression.name.lowercase()}-${unique()}"
                val reference = ImageReference.parse(name)
                client.images().copy(base, reference)
                val file = dir.resolve("$format-$compression.tar")
                client.images().export(reference, file, format, compression)

                if (format == ArchiveFormat.OCI && !containerdStore) {
                    // the graphdriver image store loads only archives with manifest.json
                    dockerd.exec("load", "-i", dockerd.copyIn(file)).error shouldContain "manifest.json"
                    continue
                }
                // the containerd image store's ID is the digest of the exported root: the manifest of this platform
                // (taken from base's index if it has one, see the PlatformFilter export option); a legacy archive has none,
                // containerd generates the same Docker schema 2 manifest kirc does
                val expectedId = when {
                    !containerdStore -> manifest.config.digest.toString()
                    format == ArchiveFormat.LEGACY -> ImageArchive.open(file).use { it.metadata().manifest.digest.toString() }
                    else -> client.images().resolve(base).manifestDigest.toString()
                }
                val loaded = docker("load", "-i", dockerd.copyIn(file))
                // an OCI layout names the image by its annotation (Docker 25+), the others by their RepoTags
                withClue("$format $compression") { loaded shouldContain name }
                withClue("$format $compression") { imageId(name) shouldBe expectedId }
                docker("run", "--rm", name).trim() shouldBe "kirc"
                docker("rmi", "-f", name)
            }
        }
    }

    @Test
    fun `zstd images - buildx zstd push to kirc round trip, kirc zstd push to docker`(@TempDir dir: Path) {
        // an image with zstd layers, as buildx pushes it with compression=zstd
        val zstd = ImageReference.parse("$REGISTRY/parity/archive-zstd:${unique()}")
        val context = dockerd.context("FROM $BUSYBOX\nRUN echo zstd > /kirc.txt\nCMD [\"cat\", \"/kirc.txt\"]\n")
        // the docker driver ignores compression=zstd. The BuildKit container (pinned image) shares the network of the
        // daemon's container (network=host inside it), so it reaches the registry by name like the daemon does.
        val builder = "kirc-parity-${unique()}"
        try {
            docker(
                "buildx",
                "create",
                "--name",
                builder,
                "--driver",
                "docker-container",
                "--driver-opt",
                "network=host",
                "--driver-opt",
                "image=$BUILDKIT",
            )
            docker(
                "buildx",
                "build",
                "--builder",
                builder,
                "--provenance=false",
                "--output",
                "type=image,name=$zstd,push=true,compression=zstd,force-compression=true,oci-mediatypes=true,registry.insecure=true",
                context,
            )
        } finally {
            dockerd.exec("buildx", "rm", "--force", builder)
        }
        val manifest = client.images().resolve(zstd).imageManifest
        manifest.layers.map { it.mediaType } shouldContain MediaTypes.OCI_LAYER_TAR_ZSTD

        // kirc pull, export and import keep the zstd image as it is
        val layout = dir.resolve("layout")
        val pulled = client.images().pull(zstd, layout, PlatformFilter.all())
        for (compression in Compression.entries) {
            val file = dir.resolve("zstd-$compression.tar")
            client.images().export(listOf(zstd), file, compression, PlatformFilter.all())
            val copy = ImageReference.parse("$REGISTRY/parity/archive-zstd-copy:${unique()}")
            ImageArchive.open(file).use { archive ->
                archive.verify()
                client.images().push(copy, archive.source()).digest shouldBe pulled.digest
            }
            crane("digest", copy.toString()).trim() shouldBe pulled.digest.toString()
        }

        // kirc pushes a docker save with zstd layers: docker pulls and runs it. layerCompression applies to uncompressed
        // layers only: the graphdriver's docker save has them, the containerd image store's has the pulled gzip blobs,
        // which are pushed as they are (the image docker push gives)
        val saved = save(base.toString(), dir.resolve("saved.tar"))
        val pushedZstd = ImageReference.parse("$REGISTRY/parity/archive-kirc-zstd:${unique()}")
        val pushed = ImageArchive.open(saved).use { client.images().push(pushedZstd, it.source(), Compression.ZSTD) }
        // the docker save of base keeps its index (with the containerd image store: the image and its attestation)
        (val layers, val mediaType, val configDescriptor = config) = client.images().resolve(pushedZstd).imageManifest
        if (containerdStore) {
            pushed.digest shouldBe Digest.parse(crane("digest", base.toString()).trim())
            layers.map { it.mediaType } shouldNotContain MediaTypes.OCI_LAYER_TAR_ZSTD
        } else {
            mediaType shouldBe MediaTypes.OCI_MANIFEST
            layers.map { it.mediaType }.shouldContainOnly(MediaTypes.OCI_LAYER_TAR_ZSTD)
        }
        docker("pull", pushedZstd.toString())
        docker("image", "inspect", "--format", "{{json .RepoDigests}}", pushedZstd.toString()) shouldContain pushed.digest.toString()
        docker("run", "--rm", pushedZstd.toString()).trim() shouldBe "kirc"
        val config = ImageConfig.parse(client.blob(pushedZstd.repositoryRef, configDescriptor.digest).use { it.readAllBytes() })
        config.platform.os shouldBe Platform.current().os
    }

    @Test
    fun `savedAs a relative reference names the loaded image like docker save of a local image`(@TempDir dir: Path) {
        // two components (team/app) and one (app), which Docker files under docker.io/library/
        for (format in ArchiveFormat.entries) {
            if (format == ArchiveFormat.OCI && !containerdStore) continue // graphdriver loads only manifest.json archives
            val tag = "${format.name.lowercase()}-${unique()}"
            for (saved in listOf("parity/saved-as:$tag", "savedas:$tag")) {
                val file = dir.resolve("$format-${saved.replace('/', '_').replace(':', '_')}.tar")
                client.images().export(base, file, format, ExportOption.savedAs(RelativeReference.parse(saved)))

                withClue("$format $saved") { docker("load", "-i", dockerd.copyIn(file)) shouldContain saved }
                docker("run", "--rm", saved).trim() shouldBe "kirc"

                // docker save of the loaded image names it like kirc did (RepoTags and the OCI index annotation)
                val resaved = save(saved, dir.resolve("resaved-$format-${saved.replace('/', '_').replace(':', '_')}.tar"))
                withClue("$format $saved RepoTags") {
                    ImageArchive.open(file).use { it.repoTags() } shouldBe ImageArchive.open(resaved).use { it.repoTags() }
                }
                if (format == ArchiveFormat.OCI) {
                    // the containerd store may add unnamed entries to its index.json; the named one must match
                    withClue("$format $saved index.json") { indexNames(file) shouldBe indexNames(resaved).filterNotNull() }
                }
                docker("rmi", "-f", saved)
            }
        }
    }

    /** The `io.containerd.image.name` annotations of the archive's `index.json`. */
    private fun indexNames(archive: Path): List<String?> = TarArchiveInputStream(Files.newInputStream(archive)).use { tar ->
        val _ = generateSequence { tar.nextEntry }.first { it.name == "index.json" }
        ImageIndex.parse(tar.readAllBytes()).manifests.map { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] }
    }

    private fun docker(vararg arguments: String): String = dockerd.docker(*arguments)

    private fun crane(vararg arguments: String): String = DockerParityEnvironment.crane(*arguments)

    /** `docker save -o <file> <reference>`, copied out of the daemon's container to [file]. */
    private fun save(reference: String, file: Path): Path {
        val path = dockerd.path(file.fileName.toString())
        docker("save", "-o", path, reference)
        return dockerd.copyOut(path, file)
    }
}
