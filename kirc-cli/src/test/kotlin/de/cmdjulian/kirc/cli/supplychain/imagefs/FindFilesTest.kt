package de.cmdjulian.kirc.cli.supplychain.imagefs

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class FindFilesTest {
    private fun FindFilesResult.paths(): List<String> = matches.map { it.path }

    @Test
    fun `globs match with double star, star and question mark`() {
        Glob("**/libssl*").matches("usr/lib/libssl.so.3").shouldBeTrue()
        Glob("**/libssl*").matches("libssl.so").shouldBeTrue()
        Glob("libssl*").matches("lib/x86_64-linux-gnu/libssl.so.3").shouldBeTrue()
        Glob("/libssl*").matches("lib/libssl.so").shouldBeFalse()
        Glob("/etc/*-release").matches("etc/os-release").shouldBeTrue()
        Glob("/etc/*-release").matches("etc/sub/os-release").shouldBeFalse()
        Glob("/usr/**").matches("usr/lib/x").shouldBeTrue()
        Glob("/usr/**/*.so").matches("usr/a.so").shouldBeTrue()
        Glob("/bin/?h").matches("bin/sh").shouldBeTrue()
        Glob("/a+b(c)").matches("a+b(c)").shouldBeTrue()
        Glob.literalPrefix("/usr/lib/jvm/default-jvm/lib/*") shouldBe "usr/lib/jvm/default-jvm/lib"
        Glob.literalPrefix("**/x") shouldBe null
    }

    @Test
    fun `finds paths of the final filesystem with whiteouts and opaque directories applied`() {
        val layers = trackedLayers(
            TarLayerBuilder()
                .dir("etc").file("etc/os-release", "ID=a\n").file("etc/lsb-release", "x")
                .dir("data").file("data/old-release", "o")
                .file("usr/lib/libssl.so.3", "elf", mode = 0b111_101_101),
            TarLayerBuilder()
                .whiteout("etc/lsb-release")
                .opaque("data").file("data/new-release", "n")
                .symlink("usr/lib/libssl.so", "libssl.so.3")
                .file("usr/lib/libssl.so.3", "elf2", mode = 0b111_101_101),
        )

        val releases = findFiles(layers.sources(), "/**/*-release")
        releases.paths() shouldContainExactly listOf("/data/new-release", "/etc/os-release")

        val ssl = findFiles(layers.sources(), "**/libssl*")
        ssl.paths() shouldContainExactly listOf("/usr/lib/libssl.so", "/usr/lib/libssl.so.3")
        ssl.matches[0].type shouldBe "symlink"
        ssl.matches[0].linkTarget shouldBe "libssl.so.3"
        ssl.matches[1].layerIndex shouldBe 1
        ssl.matches[1].size shouldBe 4
        ssl.matches[1].mode shouldBe "0755"
        ssl.truncated.shouldBeFalse()
    }

    @Test
    fun `reports hard links with their target and size`() {
        val layers =
            trackedLayers(TarLayerBuilder().file("usr/bin/python3.12", "#!python").hardlink("usr/bin/python3", "usr/bin/python3.12"))

        val link = findFiles(layers.sources(), "/usr/bin/python3").matches.single()

        link.type shouldBe "hardlink"
        link.linkTarget shouldBe "/usr/bin/python3.12"
        link.size shouldBe 8
    }

    @Test
    fun `caps the results and stops reading the layers below`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("bin/z", "z"),
            TarLayerBuilder().file("bin/a", "a").file("bin/b", "b").file("bin/c", "c"),
        )

        val result = findFiles(layers.sources(), "/bin/*", maxResults = 2)

        result.matches.size shouldBe 2
        result.truncated.shouldBeTrue()
        layers[0].opens shouldBe 0
    }

    @Test
    fun `max layers limits the walk to the top layers`() {
        val layers = trackedLayers(TarLayerBuilder().file("bin/z", "z"), TarLayerBuilder().file("bin/a", "a"))

        val result = findFiles(layers.sources(), "/bin/*", maxLayers = 1)

        result.paths() shouldContainExactly listOf("/bin/a")
        result.incomplete.shouldBeTrue()
        result.layersScanned shouldBe 1
    }

    @Test
    fun `lists a directory through a symlinked parent`() {
        val layers = trackedLayers(
            TarLayerBuilder().dir("usr/lib/jvm/java-21-openjdk/lib")
                .file("usr/lib/jvm/java-21-openjdk/lib/modules", "m")
                .file("usr/lib/jvm/java-21-openjdk/lib/libjvm.so", "j"),
            TarLayerBuilder().symlink("usr/lib/jvm/default-jvm", "java-21-openjdk"),
        )

        val result = findFiles(layers.sources(), "/usr/lib/jvm/default-jvm/lib/*")

        result.paths() shouldContainExactly listOf("/usr/lib/jvm/default-jvm/lib/libjvm.so", "/usr/lib/jvm/default-jvm/lib/modules")
        result.resolvedGlob shouldBe "/usr/lib/jvm/java-21-openjdk/lib/*"
    }

    @Test
    fun `walks the final filesystem once per path and resolves wanted hard links`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("a/x", "lower").file("a/gone", "g"),
            TarLayerBuilder().file("a/x", "upper").whiteout("a/gone").file("a/t", "target").hardlink("a/link", "a/t"),
        )
        val seen = ArrayList<String>()
        val contents = HashMap<String, String>()

        walkFinalFileSystem(layers.sources(), wants = { entry ->
            seen += entry.path
            entry.path == "a/x" || entry.path == "a/link"
        }) { entry, content ->
            val out = ByteArrayOutputStream()
            content.copyTo(out)
            contents[entry.path] = out.toString()
        }

        seen.sorted() shouldContainExactly listOf("a/link", "a/t", "a/x")
        contents shouldBe mapOf("a/x" to "upper", "a/link" to "target")
    }

    @Test
    fun `lists directories that only exist through the entries below them`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("usr/lib/a.so", "a").file("gone/x", "x").dir("etc", mode = 0b111_000_000),
            TarLayerBuilder().file("usr/share/doc/README", "r").whiteout("gone"),
        )

        val root = findFiles(layers.sources(), "/*")

        root.paths() shouldContainExactly listOf("/etc", "/usr")
        root.matches.map { it.type } shouldContainExactly listOf("directory", "directory")
        root.matches[0].mode shouldBe "0700"
        root.matches[1].mode shouldBe "0755"
        root.matches[1].layerIndex shouldBe 1
        findFiles(layers.sources(), "/usr/*").paths() shouldContainExactly listOf("/usr/lib", "/usr/share")
    }
}
