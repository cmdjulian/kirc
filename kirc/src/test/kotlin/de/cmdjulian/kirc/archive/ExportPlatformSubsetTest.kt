package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * F47: exporting a platform subset (PlatformFilter.matching selecting some platforms of an index) must work; the
 * synthesized index must not be looked up by digest in the source/registry.
 */
class ExportPlatformSubsetTest {
    private val registry = FakeRegistry()
    private val client: RegistryClient = registry.client()
    private val images = client.images()

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val subset = PlatformFilter.matching(amd64, arm64)

    @Test
    fun `registry export of a platform subset writes an archive with the selected platforms`(@TempDir dir: Path) {
        registry.put("multi", ImageBuilder.multiPlatform(), "v1")
        val target = dir.resolve("out.tar")

        images.export(registry.reference("multi:v1"), target, ArchiveFormat.DOCKER_25, subset)

        ImageArchive.open(target).use { archive ->
            val platforms = listOf(archive.metadata(amd64).platform, archive.metadata(arm64).platform)
            platforms shouldContainExactlyInAnyOrder listOf(amd64, arm64)
            archive.verify()
        }
    }

    @Test
    fun `oci layout export of a platform subset writes an archive with the selected platforms`(@TempDir dir: Path) {
        val layout = ImageBuilder.multiPlatform().writeLayout(dir.resolve("layout"))
        val target = dir.resolve("out.tar")

        ImageOperations.export(
            ImageSource.ociLayout(layout),
            ImageReference.parse("example.com/multi:v1"),
            target,
            ArchiveFormat.DOCKER_25,
            subset,
        )

        ImageArchive.open(target).use { archive ->
            val platforms = listOf(archive.metadata(amd64).platform, archive.metadata(arm64).platform)
            platforms shouldContainExactlyInAnyOrder listOf(amd64, arm64)
            archive.verify()
        }
    }
}
