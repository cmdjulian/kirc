package de.cmdjulian.kirc.cli.supplychain.imagefs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import kotlin.random.Random

class ReadFileTest {
    private fun ReadFileResult.text(): String = String(shouldBeInstanceOf<ReadFileResult.Found>().bytes)

    @Test
    fun `reads the file of the top layer that has it and never opens the layers below`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("etc/os-release", "ID=base\n"),
            TarLayerBuilder().file("etc/os-release", "ID=middle\n"),
            TarLayerBuilder().file("usr/bin/tool", "x"),
        )

        val result = readFile(layers.sources(), "/etc/os-release")

        result.text() shouldBe "ID=middle\n"
        val found = result.shouldBeInstanceOf<ReadFileResult.Found>()
        found.layerIndex shouldBe 1
        found.layerDigest shouldBe layers[1].source.digest
        found.layersOpened shouldBe 2
        found.isText.shouldBeTrue()
        layers[0].opens shouldBe 0
    }

    @Test
    fun `a whiteout in an upper layer deletes the file and stops the walk`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("etc/secret", "s"),
            TarLayerBuilder().whiteout("etc/secret"),
        )

        val result = readFile(layers.sources(), "etc/secret").shouldBeInstanceOf<ReadFileResult.NotFound>()

        result.reason shouldContain "deleted in layer 2"
        result.layersOpened shouldBe 1
        layers[0].opens shouldBe 0
    }

    @Test
    fun `a whiteout of a parent directory deletes everything below it`() {
        val layers = trackedLayers(
            TarLayerBuilder().dir("opt/app").file("opt/app/config", "c"),
            TarLayerBuilder().whiteout("opt/app"),
        )

        readFile(layers.sources(), "/opt/app/config").shouldBeInstanceOf<ReadFileResult.NotFound>().reason shouldContain "whiteout"
        layers[0].opens shouldBe 0
    }

    @Test
    fun `an opaque parent hides lower files but keeps its own layer's files`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("data/old", "old").file("data/kept", "lower"),
            TarLayerBuilder().opaque("data").file("data/kept", "upper"),
        )

        readFile(layers.sources(), "/data/kept").text() shouldBe "upper"
        readFile(layers.sources(), "/data/old").shouldBeInstanceOf<ReadFileResult.NotFound>()
        layers[0].opens shouldBe 0
    }

    @Test
    fun `a file re-added in the layer that deletes it is found`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("etc/motd", "old"),
            TarLayerBuilder().whiteout("etc/motd").file("etc/motd", "new"),
        )

        readFile(layers.sources(), "/etc/motd").text() shouldBe "new"
    }

    @Test
    fun `follows a relative symlink to a file of a lower layer`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("usr/lib/os-release", "ID=alpine\n"),
            TarLayerBuilder().symlink("etc/os-release", "../usr/lib/os-release"),
        )

        val found = readFile(layers.sources(), "/etc/os-release").shouldBeInstanceOf<ReadFileResult.Found>()

        String(found.bytes) shouldBe "ID=alpine\n"
        found.resolvedPath shouldBe "/usr/lib/os-release"
        found.layerIndex shouldBe 0
    }

    @Test
    fun `follows a symlinked directory in the middle of the path with a relative target`() {
        val layers = trackedLayers(
            TarLayerBuilder().dir("usr/lib/jvm/java-21-openjdk").file("usr/lib/jvm/java-21-openjdk/release", "JAVA_VERSION=\"21\"\n"),
            TarLayerBuilder().symlink("usr/lib/jvm/default-jvm", "java-21-openjdk"),
        )

        val found = readFile(layers.sources(), "/usr/lib/jvm/default-jvm/release").shouldBeInstanceOf<ReadFileResult.Found>()

        String(found.bytes) shouldBe "JAVA_VERSION=\"21\"\n"
        found.resolvedPath shouldBe "/usr/lib/jvm/java-21-openjdk/release"
    }

    @Test
    fun `follows a symlinked directory with an absolute target in the same layer`() {
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("usr/lib/jvm/java-21/release", "21")
                .symlink("usr/lib/jvm/default-jvm", "/usr/lib/jvm/java-21"),
        )

        readFile(layers.sources(), "/usr/lib/jvm/default-jvm/release").text() shouldBe "21"
    }

    @Test
    fun `follows chains of symlinks across layers`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("opt/real/file.txt", "real"),
            TarLayerBuilder().symlink("opt/b", "real"),
            TarLayerBuilder().symlink("opt/a", "/opt/b"),
        )

        readFile(layers.sources(), "/opt/a/file.txt").text() shouldBe "real"
    }

    @Test
    fun `a symlink never escapes the image root`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("etc/passwd", "root:x:0:0").symlink("app/link", "../../../../etc/passwd"),
        )

        readFile(layers.sources(), "/app/link").text() shouldBe "root:x:0:0"
    }

    @Test
    fun `a symlink loop ends with an error after a bounded number of hops`() {
        val layers = trackedLayers(TarLayerBuilder().symlink("a", "b").symlink("b", "a"))

        val result = readFile(layers.sources(), "/a/file").shouldBeInstanceOf<ReadFileResult.NotFound>()

        result.reason shouldContain "too many levels of symbolic links"
    }

    @Test
    fun `reads a hard link's target from its layer`() {
        val layers =
            trackedLayers(TarLayerBuilder().file("usr/bin/python3.12", "#!python").hardlink("usr/bin/python3", "usr/bin/python3.12"))

        val found = readFile(layers.sources(), "/usr/bin/python3").shouldBeInstanceOf<ReadFileResult.Found>()

        String(found.bytes) shouldBe "#!python"
        found.resolvedPath shouldBe "/usr/bin/python3.12"
        found.layersOpened shouldBe 2
    }

    @Test
    fun `caps the bytes and reports the full size`() {
        val layers = trackedLayers(TarLayerBuilder().file("big.txt", "a".repeat(100)))

        val found = readFile(layers.sources(), "big.txt", maxBytes = 10).shouldBeInstanceOf<ReadFileResult.Found>()

        found.bytes.size shouldBe 10
        found.size shouldBe 100
        found.truncated.shouldBeTrue()
    }

    @Test
    fun `binary content is no text`() {
        val layers = trackedLayers(TarLayerBuilder().file("bin/tool", byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 0, 1)))

        readFile(layers.sources(), "/bin/tool").shouldBeInstanceOf<ReadFileResult.Found>().isText.shouldBeFalse()
    }

    @Test
    fun `a text truncated inside a multi-byte character is still text`() {
        isText("aä".toByteArray().copyOf(2), truncated = true).shouldBeTrue()
        isText(byteArrayOf(0xc3.toByte()), truncated = false).shouldBeFalse()
    }

    @Test
    fun `reports directories and missing files`() {
        val layers = trackedLayers(TarLayerBuilder().dir("etc").file("etc/hosts", "h"))

        readFile(layers.sources(), "/etc").shouldBeInstanceOf<ReadFileResult.IsDirectory>()
        readFile(layers.sources(), "/").shouldBeInstanceOf<ReadFileResult.IsDirectory>()
        readFile(layers.sources(), "/etc/missing").shouldBeInstanceOf<ReadFileResult.NotFound>().reason shouldContain "no such file"
        readFile(layers.sources(), "/etc/hosts/x").shouldBeInstanceOf<ReadFileResult.NotFound>().reason shouldContain "not a directory"
    }

    @Test
    fun `stops reading the layer as soon as the file has been read`() {
        val layers = trackedLayers(TarLayerBuilder().file("first.txt", "hello").file("big.bin", Random(1).nextBytes(4 shl 20)))

        readFile(layers.sources(), "/first.txt").text() shouldBe "hello"

        layers[0].closed.shouldBeTrue()
        layers[0].bytesRead shouldBeLessThan layers[0].bytes.size.toLong()
    }

    @Test
    fun `reads from one layer selected by index, negative index, digest and digest prefix`() {
        val layers = listOf(
            TrackedLayer(TarLayerBuilder().file("etc/version", "base").build(), "sha256:aaaa1111"),
            TrackedLayer(TarLayerBuilder().file("etc/version", "middle").build(), "sha256:bbbb2222"),
            TrackedLayer(TarLayerBuilder().file("etc/other", "top").build(), "sha256:cccc3333"),
        )
        val sources = layers.map { it.source }

        readFile(sources, "/etc/version", layer = LayerSelector.Index(0)).text() shouldBe "base"
        readFile(sources, "/etc/version", layer = LayerSelector.Index(-2)).text() shouldBe "middle"
        readFile(sources, "/etc/version", layer = LayerSelector.Digest("sha256:aaaa1111")).text() shouldBe "base"
        readFile(sources, "/etc/version", layer = LayerSelector.Digest("bbbb")).text() shouldBe "middle"
        readFile(sources, "/etc/version", layer = LayerSelector.parse("-1")).shouldBeInstanceOf<ReadFileResult.NotFound>().reason shouldBe
            "not in this layer"

        val found = readFile(sources, "/etc/version", layer = LayerSelector.parse("sha256:bbbb")).shouldBeInstanceOf<ReadFileResult.Found>()
        found.layerIndex shouldBe 1
        found.layerDigest shouldBe "sha256:bbbb2222"
        found.layersOpened shouldBe 1
        layers[2].opens shouldBe 1 // only by the "-1" read
    }

    @Test
    fun `a selected layer stops its stream right after the entry`() {
        val layers = trackedLayers(TarLayerBuilder().file("etc/a", "a").file("big.bin", Random(2).nextBytes(4 shl 20)), TarLayerBuilder())

        readFile(layers.sources(), "/etc/a", layer = LayerSelector.Index(0)).text() shouldBe "a"

        layers[0].closed.shouldBeTrue()
        layers[0].bytesRead shouldBeLessThan layers[0].bytes.size.toLong()
        layers[1].opens shouldBe 0
    }

    @Test
    fun `a selected layer reports a whiteout for the path`() {
        val layers = trackedLayers(TarLayerBuilder().file("etc/a", "a"), TarLayerBuilder().whiteout("etc/a"))

        val deleted = readFile(layers.sources(), "/etc/a", layer = LayerSelector.Index(1)).shouldBeInstanceOf<ReadFileResult.Deleted>()

        deleted.whiteout shouldBe "/etc/.wh.a"
        deleted.layerIndex shouldBe 1
    }

    @Test
    fun `a selected layer reports symlinks without following them`() {
        val layers = trackedLayers(TarLayerBuilder().symlink("etc/os-release", "../usr/lib/os-release"))

        readFile(layers.sources(), "/etc/os-release", layer = LayerSelector.Index(0))
            .shouldBeInstanceOf<ReadFileResult.Symlink>().target shouldBe "../usr/lib/os-release"
    }

    @Test
    fun `an unknown layer selection names the valid range`() {
        val layers = trackedLayers(TarLayerBuilder(), TarLayerBuilder())

        shouldThrow<ImageFsException> { readFile(layers.sources(), "/x", layer = LayerSelector.Index(2)) }.message shouldBe
            "Layer 2 does not exist: the image has 2 layers (valid: 0..1, or -2..-1 from the top)"
        shouldThrow<ImageFsException> { readFile(layers.sources(), "/x", layer = LayerSelector.Index(-3)) }.message shouldContain
            "valid: 0..1"
        val unknown = shouldThrow<ImageFsException> { readFile(layers.sources(), "/x", layer = LayerSelector.Digest("sha256:ffff")) }
        unknown.message shouldContain
            "0: sha256:0000"
        shouldThrow<ImageFsException> { readFile(layers.sources(), "/x", layer = LayerSelector.Digest("sha256:")) }.message shouldContain
            "matches 2 layers"
    }
}
