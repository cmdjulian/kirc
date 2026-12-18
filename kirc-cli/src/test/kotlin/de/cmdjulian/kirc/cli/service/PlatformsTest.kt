package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.cli.MockRegistry
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class PlatformsTest {
    private val amd64 = Platform("linux", "amd64")
    private val arm64 = Platform("linux", "arm64")
    private val s390x = Platform("linux", "s390x")

    @Test
    fun `the default platform is the host's on Linux, else Linux on the host's architecture`() {
        defaultPlatform(Platform("linux", "arm", "v6")) shouldBe Platform("linux", "arm", "v6")
        defaultPlatform(Platform("darwin", "arm64", "v8")) shouldBe arm64
        defaultPlatform(Platform("windows", "amd64", osVersion = "10.0.26100.1")) shouldBe amd64
        defaultPlatform().os shouldBe "linux"
        defaultPlatform().architecture shouldBe Platform.current().architecture
        defaultPlatformFilter().toString() shouldBe "PlatformFilter(single ${defaultPlatform()})"
        platformFilter(emptyList()).toString() shouldBe defaultPlatformFilter().toString()
    }

    @Test
    fun `resolveDefault picks the image of an index for the platform and accepts a single manifest of any platform`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val (_, manifests) = registry.seedIndex("app", "multi", listOf(amd64, arm64))
            val single = registry.seedImage("app", "single", amd64)
            createClient(RegistryAccess(insecure = true), listOf(Registry(registry.authority))).use { client ->
                val images = client.images()
                fun ref(tag: String) = ImageReference.parse("${registry.authority}/app:$tag")

                // one of them is this machine's platform on CI (the library's own selection), the other is not
                for (platform in listOf(amd64, arm64)) {
                    images.resolveDefault(ref("multi"), platform).manifestDigest shouldBe manifests.getValue(platform)
                }
                images.resolveDefault(ref("single"), arm64).manifestDigest shouldBe single
                images.resolveDefault(ref("single"), s390x).manifestDigest shouldBe single
                images.resolveDefault(ref("single")).manifestDigest shouldBe single
                // an index without an image for the platform fails, even if it has one for this machine
                shouldThrow<PlatformNotFoundException> { images.resolveDefault(ref("multi"), s390x) }.message shouldContain
                    "linux/s390x"
            }
        }
    }

    @Test
    fun `metadataDefault selects from an archive like resolveDefault`(@TempDir dir: Path): Unit = runBlocking {
        MockRegistry().use { registry ->
            val (_, manifests) = registry.seedIndex("app", "multi", listOf(amd64, arm64))
            val single = registry.seedImage("app", "single", amd64)
            val multiArchive = dir.resolve("multi.tar")
            val singleArchive = dir.resolve("single.tar")
            createClient(RegistryAccess(insecure = true), listOf(Registry(registry.authority))).use { client ->
                val images = client.images()
                images.export(ImageReference.parse("${registry.authority}/app:multi"), multiArchive, platforms = PlatformFilter.all())
                images.export(ImageReference.parse("${registry.authority}/app:single"), singleArchive, platforms = PlatformFilter.all())
            }

            SuspendingImageArchive.open(multiArchive).use { archive ->
                val image = archive.image()
                for (platform in listOf(amd64, arm64)) {
                    archive.metadataDefault(image, platform).manifest.digest shouldBe manifests.getValue(platform)
                }
                shouldThrow<PlatformNotFoundException> { archive.metadataDefault(image, s390x) }.message shouldContain "linux/s390x"
            }
            SuspendingImageArchive.open(singleArchive).use { archive ->
                archive.metadataDefault(archive.image(), s390x).manifest.digest shouldBe single
                archive.metadataDefault(archive.image()).manifest.digest shouldBe single
            }
        }
    }
}
