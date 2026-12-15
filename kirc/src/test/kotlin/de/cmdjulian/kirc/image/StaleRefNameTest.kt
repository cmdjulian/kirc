package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** V65: copying an image under a digest-only reference must not keep the source's own ref name and image name. */
class StaleRefNameTest {
    private val image = ImageBuilder.image(Platform("linux", "amd64"))
    private val stale = mapOf(
        Annotations.REF_NAME to "v1",
        Annotations.CONTAINERD_IMAGE_NAME to "old.io/app:v1",
        "org.example.kept" to "yes",
    )
    private val byDigest = ImageReference.parse("example.com/app@${image.digest}")

    @Test
    fun `finish under a digest-only reference drops the source's ref name`(@TempDir dir: Path) {
        OciLayoutSink(dir).finish(byDigest, image.root.copy(annotations = stale))

        val entry = ImageIndex.parse(Files.readAllBytes(dir.resolve(OciLayout.INDEX_FILE))).manifests.single()
        entry.annotations shouldNotContainKey Annotations.REF_NAME
        entry.annotations shouldContain (Annotations.CONTAINERD_IMAGE_NAME to byDigest.toString())
        entry.annotations shouldContain ("org.example.kept" to "yes")
    }

    @Test
    fun `an exported archive index under a digest-only reference drops the source's ref name`() {
        val source = object : ImageSource by image.source() {
            override fun root() = image.root.copy(annotations = stale)
        }
        val out = ByteArrayOutputStream()

        ImageOperations.export(source, byDigest, out, ArchiveFormat.OCI)

        val entry = ImageIndex.parse(entry(out.toByteArray(), "index.json")).manifests.single()
        entry.annotations shouldNotContainKey Annotations.REF_NAME
        entry.annotations shouldContain (Annotations.CONTAINERD_IMAGE_NAME to byDigest.toString())
        entry.digest shouldBe image.digest
    }

    private fun entry(tar: ByteArray, name: String): ByteArray {
        TarArchiveInputStream(ByteArrayInputStream(tar)).use { input ->
            while (true) {
                val next = input.nextEntry ?: error("$name missing")
                if (next.name == name) return input.readBytes()
            }
        }
    }
}
