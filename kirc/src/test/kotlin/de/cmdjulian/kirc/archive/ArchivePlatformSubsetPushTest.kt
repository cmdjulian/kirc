package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldContainExactly
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Pushing a platform subset of a multi-platform archive synthesizes an index that is not in the archive. */
@Timeout(60)
class ArchivePlatformSubsetPushTest {
    private val registry = FakeRegistry()
    private val client: RegistryClient = registry.client()
    private val images = client.images()

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["oci", "docker25"])
    fun `a platform subset of a multi-platform archive is pushed as a new index`(format: String, @TempDir dir: Path) {
        val image = ImageBuilder.multiPlatform(attestations = false)
        val entries = when (format) {
            "oci" -> ArchiveBuilder.oci(Saved(image, "multi:v1"))
            else -> ArchiveBuilder.docker25(Saved(image, "multi:v1"))
        }
        val archive = Files.write(dir.resolve("app.tar"), ArchiveBuilder.tar(entries))
        val arm64 = Platform("linux", "arm64")
        val armV7 = Platform("linux", "arm", "v7")

        // currently throws CorruptArchiveException: blob <synthesized index> missing in app.tar
        images.push(registry.reference("$format:arm"), archive, PlatformFilter.matching(arm64, armV7))

        val index = ImageIndex.parse(registry.manifest(format, "arm")!!.bytes)
        index.manifests.map { it.platform } shouldContainExactly listOf(arm64, armV7)
    }
}
