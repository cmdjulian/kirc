package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.Tag
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * V18: a registry without `.`, `:` or uppercase letters that is not `localhost` (e.g. an in-cluster `registry`) has no
 * string form that parses back to it: `registry/team/app:1` reads as `docker.io/registry/team/app:1`. Such a name must
 * not be saved into a layout or archive, or sent to the Docker daemon, where it would later name a Docker Hub image.
 */
class UnparseableNameTest {
    private val image = ImageBuilder.image(Platform("linux", "amd64"))
    private val inCluster = ImageReference(Registry("registry"), Repository("team/app"), Tag("1"))

    @Test
    fun `the in-cluster reference does not parse back from its string`() {
        ImageReference.parse(inCluster.toString()).registry shouldBe Registry.DOCKER_HUB
    }

    @Test
    fun `an OCI layout refuses a name that would read back as a Docker Hub image`(@TempDir dir: Path) {
        val error = shouldThrow<IllegalArgumentException> { OciLayoutSink(dir).finish(inCluster, image.root) }

        error.message shouldContain "registry/team/app:1"
        error.message shouldContain "docker.io/registry/team/app:1"
        dir.resolve(OciLayout.INDEX_FILE).shouldNotExist()
    }

    @Test
    fun `an archive export refuses a name that would read back as a Docker Hub image`() {
        val out = ByteArrayOutputStream()

        shouldThrow<IllegalArgumentException> { ImageOperations.export(image.source(), inCluster, out) }

        out.size() shouldBe 0
    }

    @Test
    fun `an archive cannot be saved under such a name`() {
        shouldThrow<IllegalArgumentException> { ExportOption.savedAs(inCluster) }
    }

    @Test
    fun `the Docker daemon is not asked for a name that it would read as a Docker Hub image`(@TempDir dir: Path) {
        DockerDaemon.connect(dir.resolve("no-daemon.sock")).use { daemon ->
            shouldThrow<IllegalArgumentException> { daemon.exists(inCluster) }
            shouldThrow<IllegalArgumentException> { daemon.remove(inCluster) }
            shouldThrow<IllegalArgumentException> { daemon.source(inCluster) }
        }
    }

    @Test
    fun `a registry with a dot, a port or localhost is saved`(@TempDir dir: Path) {
        val sink = OciLayoutSink(dir)
        for (registry in listOf("registry.local", "registry:5000", "localhost")) {
            sink.finish(ImageReference(Registry(registry), Repository("team/app"), Tag("1")), image.root)
        }

        val names = ImageIndex.parse(Files.readAllBytes(dir.resolve(OciLayout.INDEX_FILE))).manifests.map {
            it.annotations
        }
        names.last() shouldContain (Annotations.CONTAINERD_IMAGE_NAME to "localhost/team/app:1")
        names.size shouldBe 3
    }

    @Test
    fun `a copy into an OCI layout refuses such a name before it writes anything`(@TempDir dir: Path) {
        // W65: the name was checked only in finish, after every blob had been written into the layout
        val layout = dir.resolve("layout")

        shouldThrow<IllegalArgumentException> { ImageOperations.copy(image.source(), layout, inCluster) }

        layout.shouldNotExist()
    }

    @Test
    fun `an OCI layout keeps a Docker Hub name whose repository starts like a registry`(@TempDir dir: Path) {
        // W65: the layout stores only the full name, which reads back, but its short form was required to read back too
        val hub = ImageReference.parse("docker.io/localhost/app:1")

        ImageOperations.copy(image.source(), dir, hub)

        ImageSource.ociLayout(dir, hub.toString()).root().digest shouldBe image.digest
    }

    @Test
    fun `the refusal of a Docker Hub repository that starts like a registry names its cause`() {
        // W67: the message read "localhost/app:1 reads back as localhost/app:1" and told to name the registry
        val hub = ImageReference.parse("docker.io/localhost/app:1")

        val error = shouldThrow<IllegalArgumentException> { ExportOption.savedAs(hub) }

        error.message shouldContain "reads back as localhost/app:1 (registry localhost, repository app)"
        error.message shouldContain "first component"
        error.message shouldNotContain "name the registry"
    }

    @Test
    fun `the refusal of an in-cluster registry tells to name the registry`() {
        val error = shouldThrow<IllegalArgumentException> { ExportOption.savedAs(inCluster) }

        error.message shouldContain "(registry docker.io, repository registry/team/app)"
        error.message shouldContain "name the registry with a '.' or a port"
    }
}
