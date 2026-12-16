package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.FsCatRequest
import de.cmdjulian.kirc.cli.service.FsLsRequest
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.cli.service.listImageFiles
import de.cmdjulian.kirc.cli.service.readImageFile
import de.cmdjulian.kirc.cli.service.selectLayer
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Path

class FsCommandTest {
    @TempDir
    lateinit var dir: Path

    private val image: String by lazy { "oci:${writeAlpineLayout(dir.resolve("alpine"))}" }

    @Test
    fun `fs cat prints a file byte for byte`() {
        val run = runKirc("fs", "cat", image, "/etc/passwd")

        run.status shouldBe 0
        run.out shouldBe PASSWD
    }

    @Test
    fun `fs cat writes binary content unchanged`() {
        runKirc("fs", "cat", image, "app/data.bin").stdout shouldBe BINARY_CONTENT
    }

    @Test
    fun `fs cat follows a symlinked parent directory to the JDK release file`() {
        runKirc("fs", "cat", image, "/usr/lib/jvm/default-jvm/release").out shouldContain "JAVA_VERSION=\"21.0.5\""
    }

    @Test
    fun `fs cat of a directory fails with a hint to fs ls`() {
        val run = runKirc("fs", "cat", image, "/etc")

        run.status shouldBe 1
        run.stderr shouldContain "/etc is a directory"
        run.stderr shouldContain "hint: list it with 'kirc fs ls"
    }

    @Test
    fun `fs cat of a missing and of a deleted file names the reason`() {
        runKirc("fs", "cat", image, "/nope").stderr shouldContain "/nope: no such file in the image"
        val deleted = runKirc("fs", "cat", image, "/etc/secret")
        deleted.status shouldBe 1
        deleted.stderr shouldContain "deleted in layer 2 by the whiteout /etc/.wh.secret"
    }

    @Test
    fun `fs cat --layer reads one layer, counted from the base or the top or named by digest`(): Unit = runBlocking {
        runKirc("fs", "cat", "--layer", "1", image, "/etc/secret").out shouldBe "hunter2"
        runKirc("fs", "cat", "--layer", "-1", image, "/etc/secret").stderr shouldContain "deleted in layer 2 by the whiteout"
        runKirc("fs", "cat", "--layer", "2", image, "/usr/lib/jvm/default-jvm").stderr shouldContain "is a symlink to java-21-openjdk"
        runKirc("fs", "cat", "--layer", "2", image, "/etc/passwd").stderr shouldContain "not in this layer"

        val top = listImageFiles(FsLsRequest(image, "/app/*")).entries.single().layerDigest
        runKirc("fs", "cat", "--layer", top.removePrefix("sha256:").take(12), image, "/app/data.bin").stdout shouldBe BINARY_CONTENT
    }

    @Test
    fun `fs cat --max-bytes fails for a larger file instead of printing part of it`() {
        val run = runKirc("fs", "cat", "--max-bytes", "4", image, "/etc/passwd")

        run.status shouldBe 1
        run.out shouldBe ""
        run.stderr shouldContain "more than --max-bytes 4"
    }

    @Test
    fun `fs ls lists the root by default and a directory given without wildcards`() {
        val root = runKirc("fs", "ls", image).out.lines().filter { it.isNotEmpty() }
        root.map { it.substringAfterLast(' ') } shouldContainExactly listOf("/app", "/bin", "/etc", "/lib", "/usr")
        root.first() shouldStartWith "d"

        val etc = runKirc("fs", "ls", image, "/etc").out
        etc shouldContain "-rw-r--r-- "
        etc shouldContain "/etc/passwd"
        etc shouldContain "/etc/nginx"
        (etc.contains("/etc/secret")).shouldBeFalse()
    }

    @Test
    fun `fs ls finds config files at any depth`() {
        val paths = runKirc("fs", "ls", image, "/etc/**/*.conf").out.lines().filter { it.isNotEmpty() }.map { it.substringAfterLast(' ') }

        paths shouldContainExactly listOf("/etc/nginx/conf.d/default.conf", "/etc/nginx/nginx.conf", "/etc/ssl/openssl.conf")
    }

    @Test
    fun `fs ls shows symlink targets, lists through symlinked directories and prints the mode`() {
        runKirc("fs", "ls", image, "/usr/lib/jvm").out shouldContain "/usr/lib/jvm/default-jvm -> java-21-openjdk"
        runKirc("fs", "ls", image, "/usr/lib/jvm/default-jvm").out shouldContain "/usr/lib/jvm/default-jvm/release"
        runKirc("fs", "ls", image, "/bin/busybox").out shouldStartWith "-rwxr-xr-x"
    }

    @Test
    fun `fs ls --layer lists what one layer adds`() {
        val top = runKirc("fs", "ls", "--layer", "-1", image, "/**").out
        top shouldContain "/app/data.bin"
        top shouldContain "/usr/lib/jvm/default-jvm -> java-21-openjdk"
        (top.contains("/etc/passwd")).shouldBeFalse()
        runKirc("fs", "ls", "--layer", "1", image, "/etc/ssl").out shouldContain "/etc/ssl/openssl.conf"
        runKirc("fs", "ls", "--layer", "1", image, "/etc/passwd").out shouldContain "/etc/passwd"
    }

    @Test
    fun `fs ls --json reports layers from 1 and --limit truncates`() {
        val json = Json.parseToJsonElement(runKirc("fs", "ls", "--json", "--limit", "2", image, "/etc/*").out).jsonObject

        json.getValue("entries").jsonArray.size shouldBe 2
        json.getValue("truncated").jsonPrimitive.content shouldBe "true"
        json.getValue("platform").jsonPrimitive.content shouldBe "linux/amd64"
        json.getValue("entries").jsonArray.first().jsonObject.getValue("layer").jsonPrimitive.content shouldBe "1"

        val truncated = runKirc("fs", "ls", "--limit", "1", image, "/etc/*")
        truncated.stderr shouldContain "more paths match"
    }

    @Test
    fun `fs ls of a glob without matches says so and of a missing path fails`() {
        runKirc("fs", "ls", image, "/etc/*.nothing").stderr shouldContain "no paths match"
        val missing = runKirc("fs", "ls", image, "/missing")
        missing.status shouldBe 1
        missing.stderr shouldContain "/missing: no such file in the image"
    }

    @Test
    fun `invalid layer selections are usage errors with the valid range`() {
        val zero = runKirc("fs", "ls", "--layer", "0", image)
        zero.status shouldBe 2
        zero.stderr shouldContain "layers count from 1"
        runKirc("fs", "ls", "--layer", "3", image).stderr shouldContain "layer 3 does not exist: the image has 2 layers"
        runKirc("fs", "ls", "--layer", "-3", image).stderr shouldContain "1..2 from the base, or -1..-2 from the top"
        runKirc("fs", "ls", "--layer", "deadbeef", image).stderr shouldContain "no layer has the digest 'deadbeef'"
    }

    @Test
    fun `selectLayer resolves numbers, digests and prefixes`() {
        val layers =
            listOf(
                LayerSource("sha256:aaa111") { InputStream.nullInputStream() },
                LayerSource("sha256:aab222") { InputStream.nullInputStream() },
            )

        selectLayer(layers, "1") shouldBe 0
        selectLayer(layers, "-1") shouldBe 1
        selectLayer(layers, "sha256:aab222") shouldBe 1
        selectLayer(layers, "aaa") shouldBe 0
        shouldThrow<InvalidRequestException> { selectLayer(layers, "aa") }.message shouldContain "matches layers 1, 2"
        shouldThrow<InvalidRequestException> { selectLayer(layers, " ") }.message shouldContain "must not be empty"
        shouldThrow<InvalidRequestException> { selectLayer(emptyList(), "1") }.message shouldContain "no layers"
    }

    @Test
    fun `the service reports the layer, the resolved path and whether a file is text`(): Unit = runBlocking {
        val text = readImageFile(FsCatRequest(image, "/usr/lib/jvm/default-jvm/release"))
        text.resolvedPath shouldBe "/usr/lib/jvm/java-21-openjdk/release"
        text.layer shouldBe 1
        text.isText.shouldBeTrue()
        text.mode shouldBe "0644"

        val binary = readImageFile(FsCatRequest(image, "/app/data.bin", maxBytes = 5))
        binary.isText.shouldBeFalse()
        binary.truncated.shouldBeTrue()
        binary.bytes.size shouldBe 5
        binary.layer shouldBe 2

        shouldThrow<InvalidRequestException> { readImageFile(FsCatRequest(image, " ")) }
        shouldThrow<InvalidRequestException> { readImageFile(FsCatRequest(image, "/x", maxBytes = -1)) }
        shouldThrow<InvalidRequestException> { listImageFiles(FsLsRequest(image, limit = 0)) }
        shouldThrow<OperationFailedException> { readImageFile(FsCatRequest(image, "/etc")) }
    }

    @Test
    fun `fs needs a subcommand and documents the locations`() {
        val help = runKirc("fs", "ls", "--help").out
        help shouldContain "Locations"
        help shouldContain "--layer"
        runKirc("fs", "--help").out shouldContain "cat"
    }
}
