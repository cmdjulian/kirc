package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.image.DockerParityEnvironment.BUSYBOX
import de.cmdjulian.kirc.image.DockerParityEnvironment.REGISTRY
import de.cmdjulian.kirc.image.DockerParityEnvironment.unique
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.History
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
 * Docker parity: kirc and the Docker CLI (and crane) must produce and accept the same images, byte for byte. Runs on the
 * JVM for both image stores of Docker ([DockerImageStore]), with Docker, crane and the registry in containers pinned by
 * digest ([DockerParityEnvironment]), so the results do not depend on the host. busybox comes from Docker Hub (pinned
 * by digest); if the environment cannot start (no Docker, offline), the tests are skipped unless `KIRC_IT_REQUIRED=true`.
 */
@Tag("docker-parity")
@Tag("integration")
@Timeout(300)
@ParameterizedClass(name = "{0}")
@EnumSource(DockerImageStore::class)
class DockerParityTest(private val store: DockerImageStore) {
    private val dockerd by lazy { DockerParityEnvironment.daemon(store) }
    private val client by lazy { DockerParityEnvironment.client }
    private val base: ImageReference by lazy { bases.computeIfAbsent(store) { pushBase(dockerd) } }

    private companion object {
        /** A small runnable base image per image store, built and pushed by docker once. */
        val bases = ConcurrentHashMap<DockerImageStore, ImageReference>()

        fun pushBase(dockerd: DockerParityEnvironment.DockerDaemon): ImageReference {
            val base = ImageReference.parse("$REGISTRY/parity/base:${unique()}")
            val built = dockerd.build(base.toString(), "FROM $BUSYBOX\nLABEL kirc.parity=base\n")
            check(built.exit == 0) { "cannot build the base image: ${built.error}${built.output}" }
            dockerd.docker("push", base.toString())
            return base
        }
    }

    @BeforeEach
    fun available() = DockerParityEnvironment.assumeAvailable()

    @Test
    fun `an image pushed by docker is pulled by kirc with the same digests and bytes`(@TempDir dir: Path) {
        val craneDigest = Digest.parse(crane("digest", base.toString()).trim())

        client.images().manifestDigest(base) shouldBe craneDigest
        docker("image", "inspect", "--format", "{{json .RepoDigests}}", base.toString()) shouldContain craneDigest.toString()
        val resolved = client.images().resolve(base)
        resolved.digest shouldBe craneDigest
        client.manifest(base).bytes() shouldBe craneBytes(dir, "manifest", base.toString())

        val pulled = client.images().pull(base, dir.resolve("layout"), PlatformFilter.all())

        pulled.digest shouldBe craneDigest
        for (blob in pulled.blobs) {
            val kirc = Files.readAllBytes(dir.resolve("layout/blobs/sha256/${blob.digest.hex}"))
            withClue("${blob.digest}") { kirc shouldBe craneBytes(dir, "blob", "${base.repositoryRef}@${blob.digest}") }
        }
        for (manifest in pulled.manifests) {
            val kirc = Files.readAllBytes(dir.resolve("layout/blobs/sha256/${manifest.digest.hex}"))
            kirc shouldBe craneBytes(dir, "manifest", "${base.repositoryRef}@${manifest.digest}")
        }
    }

    @Test
    fun `an image pushed by kirc is pulled and run by docker`(@TempDir dir: Path) {
        // the base as kirc pulls it, plus a layer with a script that becomes the command
        val layout = dir.resolve("base")
        val pulled = client.images().pull(base, layout, PlatformFilter.single(Platform.current()))
        fun blob(digest: Digest) = Files.readAllBytes(layout.resolve("blobs/sha256/${digest.hex}"))
        val baseManifest = ImageManifest.parse(blob(pulled.digest))
        val docker = baseManifest.mediaType == MediaTypes.DOCKER_MANIFEST
        val script =
            ImageBuilder.layer(
                mapOf("hello.sh" to "#!/bin/sh\necho hello from kirc\n"),
                if (docker) MediaTypes.DOCKER_LAYER_GZIP else MediaTypes.OCI_LAYER_TAR_GZIP,
            )
        val baseConfig = ImageConfig.parse(blob(baseManifest.config.digest))
        val config = baseConfig.copy(
            config = (baseConfig.config ?: ContainerConfig()).copy(cmd = listOf("/hello.sh")),
            rootfs = baseConfig.rootfs.copy(diffIds = baseConfig.rootfs.diffIds + script.diffId),
            history = baseConfig.history + History(created = "1970-01-01T00:00:00Z", createdBy = "kirc parity test"),
        ).encode()
        val manifest = baseManifest.copy(
            config = baseManifest.config.copy(digest = Digest.of(config), size = config.size.toLong()),
            layers = baseManifest.layers + script.descriptor,
        ).encode()
        val mediaType = baseManifest.mediaType!!
        val root = Descriptor(mediaType, Digest.of(manifest), manifest.size.toLong())
        val blobs =
            baseManifest.layers.associate { it.digest to blob(it.digest) } + (Digest.of(config) to config) +
                (Digest.of(script.bytes) to script.bytes)
        val image = TestImage(root, mapOf(root.digest to StoredManifest(mediaType, manifest)), blobs)
        val reference = ImageReference.parse("$REGISTRY/parity/hello:${unique()}")

        val pushed = client.images().push(reference, image.source())

        docker("pull", reference.toString())
        docker("image", "inspect", "--format", "{{json .RepoDigests}}", reference.toString()) shouldContain pushed.digest.toString()
        docker("run", "--rm", reference.toString()).trim() shouldBe "hello from kirc"
        crane("digest", reference.toString()).trim() shouldBe pushed.digest.toString()
    }

    @Test
    fun `kirc copy and crane copy give the same digests`() {
        val image = ImageBuilder.multiPlatform()
        val source = ImageReference.parse("$REGISTRY/parity/multi:${unique()}")
        client.images().push(source, image.source())

        val byCrane = "$REGISTRY/parity/crane-copy:${unique()}"
        val byKirc = ImageReference.parse("$REGISTRY/parity/kirc-copy:${unique()}")
        crane("copy", source.toString(), byCrane)
        client.images().copy(source, byKirc)
        crane("digest", byCrane).trim() shouldBe image.digest.toString()
        client.images().manifestDigest(byKirc) shouldBe image.digest
        crane("digest", byKirc.toString()).trim() shouldBe image.digest.toString()

        // one platform: crane copies the platform's manifest, so does kirc with a single platform
        val armByCrane = "$REGISTRY/parity/crane-copy:arm64-${unique()}"
        val armByKirc = ImageReference.parse("$REGISTRY/parity/kirc-copy:arm64-${unique()}")
        crane("copy", "--platform", "linux/arm64", source.toString(), armByCrane)
        client.images().copy(source, armByKirc, PlatformFilter.single(Platform("linux", "arm64")))
        val expected = ImageIndex.parse(image.manifestBytes()).manifests.first { it.platform == Platform("linux", "arm64") }.digest
        crane("digest", armByCrane).trim() shouldBe expected.toString()
        client.images().manifestDigest(armByKirc) shouldBe expected

        // and an image docker pushed
        val baseByCrane = "$REGISTRY/parity/crane-copy:base-${unique()}"
        val baseByKirc = ImageReference.parse("$REGISTRY/parity/kirc-copy:base-${unique()}")
        crane("copy", base.toString(), baseByCrane)
        client.images().copy(base, baseByKirc)
        client.images().manifestDigest(baseByKirc).toString() shouldBe crane("digest", baseByCrane).trim()
    }

    private fun docker(vararg arguments: String): String = dockerd.docker(*arguments)

    private fun crane(vararg arguments: String): String = DockerParityEnvironment.crane(*arguments)

    private fun craneBytes(dir: Path, command: String, reference: String): ByteArray =
        DockerParityEnvironment.craneBytes(dir, command, reference)
}
