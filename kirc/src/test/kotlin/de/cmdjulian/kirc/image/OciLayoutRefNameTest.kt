package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** V11: a `ref.name` shared by several entries of a layout must not silently resolve to whichever entry comes first. */
class OciLayoutRefNameTest {
    private val a = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("a")))
    private val b = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(ImageBuilder.layer("b")))

    private fun index(dir: Path): ImageIndex = ImageIndex.parse(Files.readAllBytes(dir.resolve(OciLayout.INDEX_FILE)))

    @Test
    fun `a name that several entries carry as ref name is rejected as ambiguous`(@TempDir dir: Path) {
        a.with(b).writeLayout(dir)
        val entries = listOf(
            a.root.copy(annotations = mapOf(Annotations.REF_NAME to "latest", Annotations.CONTAINERD_IMAGE_NAME to "reg.io/a:latest")),
            b.root.copy(annotations = mapOf(Annotations.REF_NAME to "latest", Annotations.CONTAINERD_IMAGE_NAME to "reg.io/b:latest")),
        )
        Files.write(dir.resolve(OciLayout.INDEX_FILE), ImageIndex(MediaTypes.OCI_INDEX, entries).encode())

        val error = shouldThrow<IllegalArgumentException> { ImageSource.ociLayout(dir, "latest").root() }

        error.message shouldContain "reg.io/a:latest"
        error.message shouldContain "reg.io/b:latest"
        // the full name still picks one
        ImageSource.ociLayout(dir, "reg.io/b:latest").root().digest shouldBe b.digest
    }

    @Test
    fun `images of two repositories with the same tag are kept and read back by full name only`(@TempDir dir: Path) {
        val sink = OciLayoutSink(dir)

        sink.finish(ImageReference.parse("reg.io/a:latest"), a.root)
        sink.finish(ImageReference.parse("reg.io/b:latest"), b.root)
        sink.finish(ImageReference.parse("reg.io/a:latest"), a.root)

        index(dir).manifests.map { it.digest } shouldContainExactly listOf(b.digest, a.digest)
        shouldThrow<IllegalArgumentException> { ImageSource.ociLayout(dir, "latest").root() }
        ImageSource.ociLayout(dir, "reg.io/a:latest").root().digest shouldBe a.digest
        ImageSource.ociLayout(dir, "reg.io/b:latest").root().digest shouldBe b.digest
    }

    @Test
    fun `a ref name carried by one entry still resolves`(@TempDir dir: Path) {
        a.writeLayout(dir, "v1")

        ImageSource.ociLayout(dir, "v1").root().digest shouldBe a.digest
    }
}
