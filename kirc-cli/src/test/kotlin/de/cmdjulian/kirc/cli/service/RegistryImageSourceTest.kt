package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class RegistryImageSourceTest {
    @Test
    fun `a registry image copies like any other source`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            val reference = ImageReference.parse("${registry.authority}/app:1")
            createClient(RegistryAccess(insecure = true), listOf(Registry(registry.authority))).use { client ->
                val source = RegistryImageSource(client.blocking, reference)
                source.root().digest shouldBe Digest.of(registry.manifest("app", "1")!!.second)
                SuspendingImageOperations.copy(source, ImageSink.ociLayout(dir), reference, platforms = PlatformFilter.all())
            }
            Files.list(dir.resolve("blobs/sha256")).use { it.toList() } shouldHaveSize 3
        }
    }

    @Test
    fun `a source with a cache serves the root manifest it fetched and tells the blobs it read from the cache`(@TempDir dir: Path): Unit =
        runBlocking {
            MiniRegistry().use { registry ->
                registry.tagImage("app", "1", Platform("linux", "amd64"))
                val reference = ImageReference.parse("${registry.authority}/app:1")
                val cache = CacheUse(BlobCache(dir.resolve("cache")))
                createClient(RegistryAccess(insecure = true), listOf(Registry(registry.authority))).use { client ->
                    val first = RegistryImageSource(client.blocking, reference, cache)
                    first.manifest(first.root()) shouldBe registry.manifest("app", "1")!!.second
                    SuspendingImageOperations.copy(first, ImageSink.ociLayout(dir.resolve("one")), reference)
                    val config = ImageManifest.parse(first.manifest(first.root())).config
                    first.isCached(config.digest) shouldBe false

                    val second = RegistryImageSource(client.blocking, reference, cache)
                    SuspendingImageOperations.copy(second, ImageSink.ociLayout(dir.resolve("two")), reference)
                    second.isCached(config.digest) shouldBe true
                }
            }
        }

    @Test
    fun `a planning copy reads manifests only and counts what would move`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            val reference = ImageReference.parse("${registry.authority}/app:1")
            val sink = PlanningSink()
            createClient(RegistryAccess(insecure = true), listOf(Registry(registry.authority))).use { client ->
                SuspendingImageOperations.copy(RegistryImageSource(client.blocking, reference), sink, reference)
            }
            sink.plan.manifests shouldBe 1
            sink.plan.blobs shouldBe 2
            sink.plan.bytes.toInt() shouldBeGreaterThan 0
            registry.blobReads shouldBe 0
        }
    }
}
