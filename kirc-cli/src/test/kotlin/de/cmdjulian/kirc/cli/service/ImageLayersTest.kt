package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.ALPINE_OS_RELEASE
import de.cmdjulian.kirc.cli.BINARY_CONTENT
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.PASSWD
import de.cmdjulian.kirc.cli.attachBuildKitAttestations
import de.cmdjulian.kirc.cli.pushBlob
import de.cmdjulian.kirc.cli.pushLayout
import de.cmdjulian.kirc.cli.runKirc
import de.cmdjulian.kirc.cli.writeAlpineLayout
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

@Timeout(120)
class ImageLayersTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `a registry image downloads only the layers a read needs`() {
        MiniRegistry().use { registry ->
            val reference = pushLayout(registry, writeAlpineLayout(dir.resolve("app")), "lazy/app", "1")

            val before = registry.blobReads
            runKirc("analyze", "file", "--insecure", "--no-cache", reference, "/app/data.bin").stdout shouldBe BINARY_CONTENT
            // the config and the top layer: the base layer is never fetched
            registry.blobReads - before shouldBe 2

            val again = registry.blobReads
            runKirc("analyze", "file", "--insecure", "--no-cache", reference, "/etc/passwd").out shouldBe PASSWD
            registry.blobReads - again shouldBe 3
        }
    }

    @Test
    fun `a registry image read twice is read from the blob cache the second time`() {
        MiniRegistry().use { registry ->
            val reference = pushLayout(registry, writeAlpineLayout(dir.resolve("app")), "cached/app", "1")
            val cache = dir.resolve("cache").toString()
            val cfg = dir.resolve("config.json")
            KircConfigStore.save(KircConfig(cache = KircConfig.CacheSettings(dir = cache)), cfg)

            runKirc("--config-file", cfg.toString(), "analyze", "files", "--insecure", "--format", "plain", reference).out shouldContain
                "/etc/passwd"
            val before = registry.blobReads
            runKirc("--config-file", cfg.toString(), "analyze", "file", "--insecure", reference, "/etc/passwd").out shouldBe PASSWD
            runKirc("--config-file", cfg.toString(), "analyze", "packages", "--insecure", "--format", "plain", reference).out shouldContain
                "libssl3"

            // the config and both layers come from the cache
            registry.blobReads - before shouldBe 0
            DiskBlobCache(dir.resolve("cache")).stats().count shouldBe 3
        }
    }

    @Test
    fun `an image archive is read blob by blob from a spool`() {
        val layout = writeAlpineLayout(dir.resolve("layout"))
        val archive = dir.resolve("app.tar")
        ImageOperations.export(ImageSource.ociLayout(layout), ImageReference.parse("example.com/app:1"), archive)

        runKirc("analyze", "file", archive.toString(), "/etc/os-release").out shouldBe ALPINE_OS_RELEASE
        runKirc("analyze", "files", "--format", "plain", archive.toString(), "/usr/lib/jvm/default-jvm").out shouldContain
            "/usr/lib/jvm/default-jvm/release"
        runKirc("analyze", "packages", "--format", "plain", archive.toString()).out shouldContain "apk libssl3 3.3.1-r0"
    }

    @Test
    fun `an opened OCI layout image has its manifest, config, platform and lazy layers`(): Unit = runBlocking {
        val layout = writeAlpineLayout(dir.resolve("oci"), gzipLayers = false)

        openImage("oci:$layout", null, RegistryAccess()).use { image ->
            image.platform shouldBe "linux/amd64"
            image.layers.size shouldBe 2
            image.config.config?.user shouldBe "app"
            image.index.shouldBeNull()
            image.registry.shouldBeNull()
            image.readBlob(image.manifest.config).decodeToString() shouldContain "\"User\":\"app\""
            shouldThrow<IOException> { image.readBlob(image.manifest.config, maxBytes = 4) }.message shouldContain "more than 4"
        }
    }

    @Test
    fun `a missing blob of an OCI layout fails when it is read`(): Unit = runBlocking {
        val layout = writeAlpineLayout(dir.resolve("missing"))

        openImage("oci:$layout", null, RegistryAccess()).use { image ->
            Files.delete(layout.resolve("blobs/sha256/${image.manifest.layers.last().digest.hex}"))
            shouldThrow<IOException> { image.layers.last().open() }.message shouldContain "missing from the OCI layout"
        }
    }

    @Test
    fun `dir layouts are read like an OCI layout and artifacts are no container images`(): Unit = runBlocking {
        val layout = writeAlpineLayout(dir.resolve("for-dir"))
        val copy = runKirc("copy", "oci:$layout", "dir:${dir.resolve("d")}")
        copy.status shouldBe 0
        openImage("dir:${dir.resolve("d")}", null, RegistryAccess()).use { image ->
            image.layers.size shouldBe image.manifest.layers.size
            image.layers.first().open().use { it.readAllBytes().isNotEmpty() shouldBe true }
        }
        shouldThrow<IOException> { openImage("dir:${dir.resolve("missing")}", null, RegistryAccess()) }

        MiniRegistry().use { registry ->
            val config = "{}".encodeToByteArray()
            val configDigest = pushBlob(registry, "artifact", config)
            val manifest = ImageManifest(
                MediaTypes.OCI_MANIFEST,
                Descriptor("application/vnd.example.config+json", configDigest, config.size.toLong()),
                emptyList(),
            ).encode()
            registry.putManifest("artifact", "1", MediaTypes.OCI_MANIFEST, manifest)

            shouldThrow<OperationFailedException> {
                openImage("${registry.authority}/artifact:1", null, RegistryAccess(insecure = true))
            }.message shouldContain "is an artifact"
        }
    }

    @Test
    fun `a registry image knows its registry and index`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val layout = writeAlpineLayout(dir.resolve("indexed"))
            attachBuildKitAttestations(layout, emptyList())
            val reference = pushLayout(registry, layout, "indexed/app", "1")

            openImage(reference, "linux/amd64", RegistryAccess(insecure = true)).use { image ->
                image.registry.shouldNotBeNull().reference.toString() shouldBe reference
                image.index.shouldNotBeNull().manifests.size shouldBe 2
                image.root.digest shouldBe Digest.of(image.manifestBytes(image.root))
            }
        }
    }
}
