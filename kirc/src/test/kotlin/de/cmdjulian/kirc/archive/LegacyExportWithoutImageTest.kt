package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

/** V66: a LEGACY archive can only hold container images, so exporting an artifact must fail instead of writing an empty archive. */
class LegacyExportWithoutImageTest {
    private val subject = Descriptor("application/vnd.oci.image.manifest.v1+json", ImageBuilder.image(Platform("linux", "amd64")).digest, 1)
    private val artifact = ImageBuilder.artifact(subject, "application/vnd.example.chart")
    private val reference = ImageReference.parse("example.com/org/chart:1.0")

    @Test
    fun `LEGACY export of an image without an image config is rejected before anything is written`() {
        val out = ByteArrayOutputStream()

        val error = shouldThrow<IllegalArgumentException> {
            ImageOperations.export(artifact.source(), reference, out, ArchiveFormat.LEGACY)
        }

        error.message shouldContain "example.com/org/chart:1.0"
        error.message shouldContain "LEGACY"
        out.size() shouldBe 0
    }

    @Test
    fun `the OCI format still exports such an image`() {
        val out = ByteArrayOutputStream()

        ImageOperations.export(artifact.source(), reference, out, ArchiveFormat.OCI)

        out.size() shouldBeGreaterThan 0
    }
}
