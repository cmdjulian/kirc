package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.IntegrationRegistries
import de.cmdjulian.kirc.client.IntegrationRegistries.Target
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.History
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import org.assertj.core.api.Assertions.assertThat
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
 * Docker parity: kirc and the Docker CLI (and crane) must produce and accept the same images, byte for byte. Runs on the
 * JVM when a Docker daemon is available (CI requires it), against the integration registry `registry2.anonymous`, which
 * Docker treats as insecure because it listens on 127.0.0.1. Pulls `busybox` from Docker Hub once; if that fails (offline,
 * rate limit), the tests are skipped unless `KIRC_IT_REQUIRED=true`.
 */
@Tag("docker-parity")
@Tag("integration")
@Timeout(300)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DockerParityTest {
    private val target = Target.REGISTRY2_ANONYMOUS
    private val createdImages = CopyOnWriteArrayList<String>()
    private lateinit var client: RegistryClient
    private lateinit var base: ImageReference
    private lateinit var crane: String

    @BeforeAll
    fun setUp() {
        Assumptions.assumeTrue(System.getProperty("org.graalvm.nativeimage.imagecode") == null) { "Docker parity runs on the JVM only" }
        IntegrationRegistries.assumeAvailable()
        requireTool("docker", exec("docker", "info").exit == 0) { "no Docker daemon" }
        crane = listOfNotNull(System.getenv("CRANE"), "crane", System.getProperty("user.home") + "/go/bin/crane")
            .firstOrNull { runCatching { exec(it, "version").exit == 0 }.getOrDefault(false) }
            ?: "crane".also { requireTool("crane", false) { "not found, set CRANE or put it on the PATH" } }
        client = target.client()

        // a small runnable base image, pushed by docker
        base = ImageReference.parse("${target.registry}/parity/base:${unique()}")
        // busybox comes from Docker Hub: offline or rate-limited, the tests are skipped unless they are required (CI)
        val built = exec("docker", "build", "--quiet", "-t", base.toString(), "-", input = "FROM busybox:1.37.0\nLABEL kirc.parity=base\n")
        requireTool("busybox:1.37.0", built.exit == 0) { "cannot build the base image (Docker Hub unreachable?): ${built.error}${built.output}" }
        createdImages += base.toString()
        docker("push", base.toString())
    }

    @AfterAll
    fun tearDown() {
        if (::client.isInitialized) client.close()
        createdImages.forEach { exec("docker", "rmi", "-f", it) }
    }

    /** Skips without the tool, fails if the integration tests are required (CI). */
    private fun requireTool(tool: String, available: Boolean, reason: () -> String) {
        if (System.getenv("KIRC_IT_REQUIRED") == "true") check(available) { "$tool required: ${reason()}" }
        Assumptions.assumeTrue(available) { "$tool unavailable: ${reason()}" }
    }

    @Test
    fun `an image pushed by docker is pulled by kirc with the same digests and bytes`(@TempDir dir: Path) {
        val craneDigest = Digest.parse(crane("digest", base.toString()).trim())

        assertThat(client.images().manifestDigest(base)).isEqualTo(craneDigest)
        assertThat(docker("image", "inspect", "--format", "{{json .RepoDigests}}", base.toString())).contains(craneDigest.toString())
        val resolved = client.images().resolve(base)
        assertThat(resolved.digest).isEqualTo(craneDigest)
        assertThat(client.manifest(base).bytes()).isEqualTo(craneBytes(dir, "manifest", base.toString()))

        val pulled = client.images().pull(base, dir.resolve("layout"), PullOptions.builder().platforms(PlatformFilter.all()).build())

        assertThat(pulled.digest).isEqualTo(craneDigest)
        for (blob in pulled.blobs) {
            val kirc = Files.readAllBytes(dir.resolve("layout/blobs/sha256/${blob.digest.hex}"))
            assertThat(kirc).describedAs("${blob.digest}").isEqualTo(craneBytes(dir, "blob", "${base.registry}/${base.path}@${blob.digest}"))
        }
        for (manifest in pulled.manifests) {
            val kirc = Files.readAllBytes(dir.resolve("layout/blobs/sha256/${manifest.digest.hex}"))
            assertThat(kirc).isEqualTo(craneBytes(dir, "manifest", "${base.registry}/${base.path}@${manifest.digest}"))
        }
    }

    @Test
    fun `an image pushed by kirc is pulled and run by docker`(@TempDir dir: Path) {
        // the base as kirc pulls it, plus a layer with a script that becomes the command
        val layout = dir.resolve("base")
        val pulled = client.images().pull(base, layout, PullOptions.builder().platforms(PlatformFilter.single(Platform.current())).build())
        fun blob(digest: Digest) = Files.readAllBytes(layout.resolve("blobs/sha256/${digest.hex}"))
        val baseManifest = ImageManifest.parse(blob(pulled.digest))
        val docker = baseManifest.mediaType == MediaTypes.DOCKER_MANIFEST
        val script = ImageBuilder.layer(mapOf("hello.sh" to "#!/bin/sh\necho hello from kirc\n"), if (docker) MediaTypes.DOCKER_LAYER_GZIP else MediaTypes.OCI_LAYER_TAR_GZIP)
        val baseConfig = ImageConfig.parse(blob(baseManifest.config.digest))
        val config = baseConfig.copy(
            config = (baseConfig.config ?: de.cmdjulian.kirc.model.ContainerConfig()).copy(cmd = listOf("/hello.sh")),
            rootfs = baseConfig.rootfs.copy(diffIds = baseConfig.rootfs.diffIds + script.diffId),
            history = baseConfig.history + History(created = "1970-01-01T00:00:00Z", createdBy = "kirc parity test"),
        ).encode()
        val manifest = baseManifest.copy(
            config = baseManifest.config.copy(digest = Digest.of(config), size = config.size.toLong()),
            layers = baseManifest.layers + script.descriptor,
        ).encode()
        val mediaType = baseManifest.mediaType!!
        val root = Descriptor(mediaType, Digest.of(manifest), manifest.size.toLong())
        val blobs = baseManifest.layers.associate { it.digest to blob(it.digest) } + (Digest.of(config) to config) + (Digest.of(script.bytes) to script.bytes)
        val image = TestImage(root, mapOf(root.digest to (mediaType to manifest)), blobs)
        val reference = ImageReference.parse("${target.registry}/parity/hello:${unique()}")

        val pushed = client.images().push(reference, image.source())
        createdImages += reference.toString()

        docker("pull", reference.toString())
        assertThat(docker("image", "inspect", "--format", "{{json .RepoDigests}}", reference.toString())).contains(pushed.digest.toString())
        assertThat(docker("run", "--rm", reference.toString()).trim()).isEqualTo("hello from kirc")
        assertThat(crane("digest", reference.toString()).trim()).isEqualTo(pushed.digest.toString())
    }

    @Test
    fun `kirc copy and crane copy give the same digests`() {
        val image = ImageBuilder.multiPlatform()
        val source = ImageReference.parse("${target.registry}/parity/multi:${unique()}")
        client.images().push(source, image.source())

        val byCrane = "${target.registry}/parity/crane-copy:${unique()}"
        val byKirc = ImageReference.parse("${target.registry}/parity/kirc-copy:${unique()}")
        crane("copy", source.toString(), byCrane)
        client.images().copy(source, byKirc)
        assertThat(crane("digest", byCrane).trim()).isEqualTo(image.digest.toString())
        assertThat(client.images().manifestDigest(byKirc)).isEqualTo(image.digest)
        assertThat(crane("digest", byKirc.toString()).trim()).isEqualTo(image.digest.toString())

        // one platform: crane copies the platform's manifest, so does kirc with a single platform
        val armByCrane = "${target.registry}/parity/crane-copy:arm64-${unique()}"
        val armByKirc = ImageReference.parse("${target.registry}/parity/kirc-copy:arm64-${unique()}")
        crane("copy", "--platform", "linux/arm64", source.toString(), armByCrane)
        client.images().copy(source, armByKirc, CopyOptions.builder().platforms(PlatformFilter.single(Platform("linux", "arm64"))).build())
        val expected = ImageIndex.parse(image.manifestBytes()).manifests.first { it.platform == Platform("linux", "arm64") }.digest
        assertThat(crane("digest", armByCrane).trim()).isEqualTo(expected.toString())
        assertThat(client.images().manifestDigest(armByKirc)).isEqualTo(expected)

        // and an image docker pushed
        val baseByCrane = "${target.registry}/parity/crane-copy:base-${unique()}"
        val baseByKirc = ImageReference.parse("${target.registry}/parity/kirc-copy:base-${unique()}")
        crane("copy", base.toString(), baseByCrane)
        client.images().copy(base, baseByKirc)
        assertThat(client.images().manifestDigest(baseByKirc).toString()).isEqualTo(crane("digest", baseByCrane).trim())
    }

    private fun unique() = UUID.randomUUID().toString().take(8)

    private class Result(val exit: Int, val output: String, val error: String)

    private fun exec(vararg command: String, input: String? = null): Result {
        val out = File.createTempFile("kirc-parity", ".out")
        val err = File.createTempFile("kirc-parity", ".err")
        try {
            val process = ProcessBuilder(*command).redirectOutput(out).redirectError(err).start()
            process.outputStream.use { if (input != null) it.write(input.encodeToByteArray()) }
            if (!process.waitFor(240, TimeUnit.SECONDS)) {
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

    /** The bytes crane prints for `crane <command> <reference>`. */
    private fun craneBytes(dir: Path, command: String, reference: String): ByteArray {
        val file = Files.createTempFile(dir, "crane", ".out")
        val process = ProcessBuilder(crane, "--insecure", command, reference).redirectOutput(file.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0) { "crane $command $reference failed" }
        return Files.readAllBytes(file)
    }
}
