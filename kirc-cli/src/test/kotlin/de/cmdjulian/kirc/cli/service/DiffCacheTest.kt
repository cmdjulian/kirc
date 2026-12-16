package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.IMAGE_A
import de.cmdjulian.kirc.cli.IMAGE_B
import de.cmdjulian.kirc.cli.MockRegistry
import de.cmdjulian.kirc.cli.encodeImage
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.withClue
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** A diff of the files and the packages of two registry images reads every layer once, whatever the blob cache keeps. */
@Timeout(120)
class DiffCacheTest {
    @TempDir
    lateinit var dir: Path

    private fun MockRegistry.images(): List<String> {
        val layers = HashSet<String>()
        for ((tag, image) in listOf("a" to IMAGE_A, "b" to IMAGE_B)) {
            val (manifest, config, blobs) = encodeImage(image)
            putBlob(REPO, config)
            blobs.forEach { layers += putBlob(REPO, it).toString() }
            putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest, tag = tag)
        }
        return layers.toList()
    }

    private fun diff(registry: MockRegistry, cache: DiskBlobCache?) = runBlocking {
        diffImages(
            DiffRequest(
                "${registry.authority}/$REPO:a",
                "${registry.authority}/$REPO:b",
                types = setOf(DiffType.FILES, DiffType.PACKAGES),
                access = RegistryAccess(insecure = true, cache = cache),
            ),
        )
    }

    private fun assertEachLayerDownloadedOnce(cache: DiskBlobCache?) {
        MockRegistry().use { registry ->
            val layers = registry.images()

            diff(registry, cache).report.files.shouldNotBeNull()

            withClue("the base layer both share is one of them: ${registry.blobDownloads}") {
                layers.forEach { layer ->
                    registry.blobDownloads shouldContainKey layer
                    registry.blobDownloads[layer] shouldBe 1
                }
            }
        }
    }

    @Test
    fun `a cache that keeps nothing (KIRC_CACHE_MAX=0) downloads each layer once`() {
        assertEachLayerDownloadedOnce(DiskBlobCache(dir.resolve("cache"), maxBytes = 0))
    }

    @Test
    fun `a cache too small for the layers downloads each layer once`() {
        assertEachLayerDownloadedOnce(DiskBlobCache(dir.resolve("cache"), maxBytes = 1))
    }

    @Test
    fun `a cache that keeps the layers downloads each once and the next diff none`() {
        val cache = DiskBlobCache(dir.resolve("cache"))
        assertEachLayerDownloadedOnce(cache)
        withClue("its layers and both configs") { cache.stats().count shouldBe CACHED_BLOBS }
    }

    @Test
    fun `without a cache each layer is downloaded once`() {
        assertEachLayerDownloadedOnce(null)
    }

    private companion object {
        const val REPO = "diffcache/app"
        const val CACHED_BLOBS = 5
    }
}
