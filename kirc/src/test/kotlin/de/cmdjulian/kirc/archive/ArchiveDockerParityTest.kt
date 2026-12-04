package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ExportOptions
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.PullOptions
import de.cmdjulian.kirc.image.PushOptions
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Docker parity of archives: `docker save` output is imported by kirc, kirc's exports are loaded by `docker load`, and
 * zstd images go both ways. Runs on the JVM when a Docker daemon is available (CI requires it), against
 * `registry2.anonymous` (insecure for Docker as it listens on 127.0.0.1), with `busybox:1.37.0` from Docker Hub.
 *
 * What `docker save` writes depends on the image store of the daemon:
 * - containerd image store: the blobs as pulled (compressed layers, original manifests), and the index of a
 *   multi-platform image with only the platforms that were pulled (containerd's `WithSkipMissing`). kirc pushes the
 *   blobs as they are and, like `docker push`, only the platform the archive has, so the digest equals what
 *   `docker push` of the same image gives. (Checked with Docker 29.10 `docker:29-dind`, see docs/v2-plan.md.)
 * - graphdriver (overlay2, the default before Docker 29 on upgraded hosts): uncompressed layers (Docker 25+ in an OCI
 *   layout with `…layer.v1.tar` layers). `docker push` does not compress them again but reuses the compressed blobs
 *   it pulled, which a `docker save` archive does not contain, so no tool can reproduce its digest from the archive.
 *   kirc compresses them deterministically: the config (the image ID) and the diff ids equal Docker's, the manifest
 *   digest is the same for every compression of the archive, and Docker pulls and runs the image.
 */
@Tag("docker-parity")
@Tag("integration")
@Timeout(600)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ArchiveDockerParityTest {
    private val target = Target.REGISTRY2_ANONYMOUS
    private val createdImages = CopyOnWriteArrayList<String>()
    private lateinit var client: RegistryClient
    private lateinit var base: ImageReference
    private lateinit var crane: String
    private var containerdStore = false

    @BeforeAll
    fun setUp() {
        Assumptions.assumeTrue(System.getProperty("org.graalvm.nativeimage.imagecode") == null) { "Docker parity runs on the JVM only" }
        IntegrationRegistries.assumeAvailable()
        requireTool("docker", exec("docker", "info").exit == 0) { "no Docker daemon" }
        crane = listOfNotNull(System.getenv("CRANE"), "crane", System.getProperty("user.home") + "/go/bin/crane")
            .firstOrNull { runCatching { exec(it, "version").exit == 0 }.getOrDefault(false) }
            ?: "crane".also { requireTool("crane", false) { "not found, set CRANE or put it on the PATH" } }
        containerdStore = "io.containerd.snapshotter" in docker("info", "--format", "{{json .DriverStatus}}")
        client = target.client()

        // BuildKit does not add the images it builds from to the image store, so busybox is pulled first: the
        // multi-platform test saves it (with the containerd image store: the index with only this platform)
        val pulled = exec("docker", "pull", "--quiet", "busybox:1.37.0")
        requireTool("busybox:1.37.0", pulled.exit == 0) { "cannot pull it (Docker Hub unreachable?): ${pulled.error}${pulled.output}" }
        base = ImageReference.parse("${target.registry}/parity/archive-base:${unique()}")
        val built = exec("docker", "build", "--quiet", "-t", base.toString(), "-", input = "FROM busybox:1.37.0\nRUN echo kirc > /kirc.txt\nCMD [\"cat\", \"/kirc.txt\"]\n")
        requireTool("busybox:1.37.0", built.exit == 0) { "cannot build the base image (Docker Hub unreachable?): ${built.error}${built.output}" }
        createdImages += base.toString()
        docker("push", base.toString())
    }

    @AfterAll
    fun tearDown() {
        if (::client.isInitialized) client.close()
        createdImages.forEach { exec("docker", "rmi", "-f", it) }
    }

    private fun requireTool(tool: String, available: Boolean, reason: () -> String) {
        if (System.getenv("KIRC_IT_REQUIRED") == "true") check(available) { "$tool required: ${reason()}" }
        Assumptions.assumeTrue(available) { "$tool unavailable: ${reason()}" }
    }

    private fun imageId(reference: String): String = docker("image", "inspect", "--format", "{{.Id}}", reference).trim()

    @Test
    fun `docker save of a pulled multi-platform image is imported like docker push`(@TempDir dir: Path) {
        // busybox:1.37.0 was pulled from Docker Hub for this machine only (in setUp)
        val tagged = "${target.registry}/parity/busybox:${unique()}"
        docker("tag", "busybox:1.37.0", tagged)
        createdImages += tagged
        docker("push", tagged)
        val pushedByDocker = Digest.parse(crane("digest", tagged).trim())
        val dockerConfig = client.images().resolve(tagged).config.digest

        val saved = dir.resolve("busybox.tar")
        docker("save", "-o", saved.toString(), "busybox:1.37.0")
        val reference = ImageReference.parse("${target.registry}/parity/busybox-import:${unique()}")
        val pushed = ImageArchive.open(saved).use { archive ->
            archive.repoTags() shouldContain "busybox:1.37.0"
            archive.metadata().configDigest shouldBe dockerConfig
            client.images().push(reference, archive.source())
        }
        createdImages += reference.toString()
        crane("digest", reference.toString()).trim() shouldBe pushed.digest.toString()
        withClue("config = image ID") { client.images().resolve(reference).config.digest shouldBe dockerConfig }
        if (containerdStore) withClue("containerd store: the pulled platform as pulled") { pushed.digest shouldBe pushedByDocker }
        docker("pull", reference.toString())
        docker("run", "--rm", reference.toString(), "echo", "kirc").trim() shouldBe "kirc"
    }

    @Test
    fun `docker save as tar, tar gz and tar zst is imported by kirc like docker push`(@TempDir dir: Path) {
        val pushedByDocker = Digest.parse(crane("digest", base.toString()).trim())
        val saved = dir.resolve("saved.tar")
        docker("save", "-o", saved.toString(), base.toString())
        val bytes = Files.readAllBytes(saved)
        val files = listOf(
            saved,
            Files.write(dir.resolve("saved.tar.gz"), ArchiveBuilder.compress(bytes, Compression.GZIP)),
            zstdCli(saved) ?: Files.write(dir.resolve("saved.tar.zst"), ArchiveBuilder.compress(bytes, Compression.ZSTD)),
        )
        // with the containerd image store, docker build and push give an index with the image and its attestation
        val dockerManifest = client.images().resolve(base).imageManifest
        val digests = files.map { file ->
            val reference = ImageReference.parse("${target.registry}/parity/archive-import:${unique()}")
            val pushed = ImageArchive.open(file).use { archive ->
                archive.repoTags().shouldContainExactly(base.familiarString)
                val metadata = archive.metadata()
                metadata.configDigest shouldBe dockerManifest.config.digest
                client.images().push(reference, archive.source())
            }
            createdImages += reference.toString()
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
                val name = "${target.registry}/parity/archive-export:${format.name.lowercase()}-${compression.name.lowercase()}-${unique()}"
                val reference = ImageReference.parse(name)
                client.images().copy(base, reference)
                val file = dir.resolve("$format-$compression.tar")
                client.images().export(reference, file, ExportOptions.builder().format(format).compression(compression).build())

                if (format == ArchiveFormat.OCI && !containerdStore) {
                    // the graphdriver image store loads only archives with manifest.json
                    exec("docker", "load", "-i", file.toString()).error shouldContain "manifest.json"
                    continue
                }
                // the containerd image store's ID is the digest of the exported root: the manifest of this platform
                // (taken from base's index if it has one, see ExportOptions.platforms); a legacy archive has none,
                // containerd generates the same Docker schema 2 manifest kirc does
                val expectedId = when {
                    !containerdStore -> manifest.config.digest.toString()
                    format == ArchiveFormat.LEGACY -> ImageArchive.open(file).use { it.metadata().manifest.digest.toString() }
                    else -> client.images().resolve(base).manifestDigest.toString()
                }
                val loaded = docker("load", "-i", file.toString())
                createdImages += name
                // an OCI layout names the image by its annotation (Docker 25+), the others by their RepoTags
                withClue("$format $compression") { loaded shouldContain name }
                withClue("$format $compression") { imageId(name) shouldBe expectedId }
                docker("run", "--rm", name).trim() shouldBe "kirc"
                exec("docker", "rmi", "-f", name)
            }
        }
    }

    @Test
    fun `zstd images - buildx zstd push to kirc round trip, kirc zstd push to docker`(@TempDir dir: Path) {
        // an image with zstd layers, as buildx pushes it with compression=zstd
        val zstd = ImageReference.parse("${target.registry}/parity/archive-zstd:${unique()}")
        val context = Files.createDirectories(dir.resolve("context"))
        Files.writeString(context.resolve("Dockerfile"), "FROM busybox:1.37.0\nRUN echo zstd > /kirc.txt\nCMD [\"cat\", \"/kirc.txt\"]\n")
        // the docker driver ignores compression=zstd, a BuildKit container on the host network reaches 127.0.0.1
        val builder = "kirc-parity-${unique()}"
        val built = try {
            exec("docker", "buildx", "create", "--name", builder, "--driver", "docker-container", "--driver-opt", "network=host")
            exec(
                "docker", "buildx", "build", "--builder", builder, "--provenance=false",
                "--output", "type=image,name=$zstd,push=true,compression=zstd,force-compression=true,oci-mediatypes=true,registry.insecure=true",
                context.toString(),
            )
        } finally {
            exec("docker", "buildx", "rm", "--force", builder)
        }
        // no BuildKit container (e.g. its image cannot be pulled) skips the test, CI fails
        requireTool("docker buildx with a docker-container builder", built.exit == 0) { built.error.lines().lastOrNull { it.isNotBlank() }.orEmpty() }
        val source = zstd
        val manifest = client.images().resolve(source).imageManifest
        manifest.layers.map { it.mediaType } shouldContain MediaTypes.OCI_LAYER_TAR_ZSTD

        // kirc pull, export and import keep the zstd image as it is
        val layout = dir.resolve("layout")
        val pulled = client.images().pull(source, layout, PullOptions.builder().platforms(PlatformFilter.all()).build())
        for (compression in Compression.entries) {
            val file = dir.resolve("zstd-$compression.tar")
            client.images().export(listOf(source), file, ExportOptions.builder().compression(compression).platforms(PlatformFilter.all()).build())
            val copy = ImageReference.parse("${target.registry}/parity/archive-zstd-copy:${unique()}")
            ImageArchive.open(file).use { archive ->
                archive.verify()
                client.images().push(copy, archive.source()).digest shouldBe pulled.digest
            }
            crane("digest", copy.toString()).trim() shouldBe pulled.digest.toString()
        }

        // kirc pushes a docker save with zstd layers: docker pulls and runs it. layerCompression applies to uncompressed
        // layers only: the graphdriver's docker save has them, the containerd image store's has the pulled gzip blobs,
        // which are pushed as they are (the image docker push gives)
        val saved = dir.resolve("saved.tar")
        docker("save", "-o", saved.toString(), base.toString())
        val pushedZstd = ImageReference.parse("${target.registry}/parity/archive-kirc-zstd:${unique()}")
        val pushed = ImageArchive.open(saved).use { client.images().push(pushedZstd, it.source(), PushOptions.builder().layerCompression(Compression.ZSTD).build()) }
        createdImages += pushedZstd.toString()
        // the docker save of base keeps its index (with the containerd image store: the image and its attestation)
        val pushedManifest = client.images().resolve(pushedZstd).imageManifest
        if (containerdStore) {
            pushed.digest shouldBe Digest.parse(crane("digest", base.toString()).trim())
            pushedManifest.layers.map { it.mediaType } shouldNotContain MediaTypes.OCI_LAYER_TAR_ZSTD
        } else {
            pushedManifest.mediaType shouldBe MediaTypes.OCI_MANIFEST
            pushedManifest.layers.map { it.mediaType }.shouldContainOnly(MediaTypes.OCI_LAYER_TAR_ZSTD)
        }
        docker("pull", pushedZstd.toString())
        docker("image", "inspect", "--format", "{{json .RepoDigests}}", pushedZstd.toString()) shouldContain pushed.digest.toString()
        docker("run", "--rm", pushedZstd.toString()).trim() shouldBe "kirc"
        val config = ImageConfig.parse(client.blob(pushedZstd.repositoryRef, pushedManifest.config.digest).use { it.readAllBytes() })
        config.platform.os shouldBe Platform.current().os
    }

    /** `zstd` of the CLI if installed (`docker save | zstd`), else `null`. */
    private fun zstdCli(file: Path): Path? {
        val result = runCatching { exec("zstd", "-q", "-f", file.toString(), "-o", "$file.zst") }.getOrNull() ?: return null
        return if (result.exit == 0) Path.of("$file.zst") else null
    }

    private fun unique() = UUID.randomUUID().toString().take(8)

    private class Result(val exit: Int, val output: String, val error: String)

    private fun exec(vararg command: String, input: String? = null): Result {
        val out = File.createTempFile("kirc-parity", ".out")
        val err = File.createTempFile("kirc-parity", ".err")
        try {
            val process = ProcessBuilder(*command).redirectOutput(out).redirectError(err).start()
            process.outputStream.use { if (input != null) it.write(input.encodeToByteArray()) }
            if (!process.waitFor(300, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("${command.joinToString(" ")} timed out")
            }
            return Result(process.exitValue(), out.readText(), err.readText())
        } finally {
            out.delete()
            err.delete()
        }
    }

    private fun checked(vararg command: String, input: String? = null): String {
        val result = exec(*command, input = input)
        check(result.exit == 0) { "${command.joinToString(" ")} failed (${result.exit}): ${result.error}${result.output}" }
        return result.output
    }

    private fun docker(vararg arguments: String, input: String? = null): String = checked("docker", *arguments, input = input)

    private fun crane(vararg arguments: String): String = checked(crane, "--insecure", *arguments)
}
