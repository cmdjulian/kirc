package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** The name a `kirc copy` out of an OCI layout or archive gives the image at its destination (W03, W22, W64). */
class CopyImageNamingTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `an oci source selects one of several images with the same tag by its full name`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val app = registry.seedImage("app", "latest", Platform("linux", "amd64"))
            registry.seedImage("other", "latest", Platform("linux", "amd64"))
            val layout = dir.resolve("layout")
            copy("--src-insecure", "${registry.authority}/app:latest", "oci:$layout")
            copy("--src-insecure", "${registry.authority}/other:latest", "oci:$layout")

            val target = dir.resolve("target")
            copy("oci:$layout:${registry.authority}/app:latest", "oci:$target")

            entries(target).map { it.digest } shouldContainExactly listOf(app)
        }
    }

    @Test
    fun `an oci destination named by a full reference records that name`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val layout = dir.resolve("layout")

            copy("--src-insecure", "${registry.authority}/app:v1", "oci:$layout:example.com/team/app:2")

            names(layout) shouldContainExactly listOf("example.com/team/app:2" to "2")
        }
    }

    @Test
    fun `copying out of an oci layout keeps the name the layout records`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val layout = dir.resolve("layout")
            copy("--src-insecure", "${registry.authority}/app:v1", "oci:$layout")

            val copied = dir.resolve("copied")
            copy("oci:$layout", "oci:$copied")
            names(copied) shouldContainExactly listOf("${registry.authority}/app:v1" to "v1")

            val archive = dir.resolve("app.tar")
            copy("oci:$layout:v1", archive.toString())
            SuspendingImageArchive.open(archive).use { it.repoTags() shouldContainExactly listOf("${registry.authority}/app:v1") }
        }
    }

    @Test
    fun `copying out of an oci layout without names keeps its ref name as the tag`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val layout = dir.resolve("layout")
            copy("--src-insecure", "${registry.authority}/app:v1", "oci:$layout")
            // a layout written by skopeo or buildx: org.opencontainers.image.ref.name only
            val index = ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json")))
            val stripped =
                index.copy(manifests = index.manifests.map { it.copy(annotations = it.annotations - Annotations.CONTAINERD_IMAGE_NAME) })
            Files.write(layout.resolve("index.json"), stripped.encode())

            val copied = dir.resolve("copied")
            copy("oci:$layout", "oci:$copied")

            names(copied) shouldContainExactly listOf("localhost/local:v1" to "v1")
        }
    }

    @Test
    fun `copying an archive image selected by one of its names keeps that name`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val (mediaType, bytes) = registry.manifest("app", "v1")!!
            registry.putManifest("app", mediaType, bytes, tag = "t2")
            val archive = dir.resolve("two-tags.tar")
            RegistryClient.create().use { client ->
                val references = listOf("v1", "t2").map { ImageReference.parse("${registry.authority}/app:$it") }
                client.images().export(references, archive, PlatformFilter.all())
            }

            val layout = dir.resolve("layout")
            copy("archive:$archive:${registry.authority}/app:t2", "oci:$layout")
            names(layout) shouldContainExactly listOf("${registry.authority}/app:t2" to "t2")

            val selected = dir.resolve("selected.tar")
            copy("archive:$archive:${registry.authority}/app:t2", selected.toString())
            SuspendingImageArchive.open(selected).use { it.repoTags() shouldContainExactly listOf("${registry.authority}/app:t2") }
        }
    }

    @Test
    fun `copying an archive image selected by its ref name keeps the image's repository with that tag`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val layout = dir.resolve("layout")
            copy("--src-insecure", "${registry.authority}/app:v1", "oci:$layout")
            val archive = dir.resolve("layout.tar")
            copy("oci:$layout", "oci-archive:$archive")

            val copied = dir.resolve("copied")
            copy("archive:$archive:v1", "oci:$copied")

            names(copied).single().second shouldBe "v1"
        }
    }

    private fun entries(layout: Path): List<Descriptor> = ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json"))).manifests

    private fun names(layout: Path): List<Pair<String?, String?>> =
        entries(layout).map { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] to it.annotations[Annotations.REF_NAME] }

    private suspend fun copy(vararg args: String) {
        val prev = System.out
        try {
            System.setOut(PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8))
            CopyCommand().parse(listOf("-q", *args))
        } finally {
            System.setOut(prev)
        }
    }
}
