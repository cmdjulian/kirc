package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.FsCatRequest
import de.cmdjulian.kirc.cli.service.FsLsRequest
import de.cmdjulian.kirc.cli.service.FsSort
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.cli.service.listImageFiles
import de.cmdjulian.kirc.cli.service.readImageFile
import de.cmdjulian.kirc.cli.service.selectLayer
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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

class AnalyzeCommandTest {
    @TempDir
    lateinit var dir: Path

    private val image: String by lazy { "oci:${writeAlpineLayout(dir.resolve("alpine"))}" }

    @Test
    fun `analyze file prints a file byte for byte`() {
        val run = runKirc("analyze", "file", image, "/etc/passwd")

        run.status shouldBe 0
        run.out shouldBe PASSWD
    }

    @Test
    fun `analyze file writes binary content unchanged`() {
        runKirc("analyze", "file", image, "app/data.bin").stdout shouldBe BINARY_CONTENT
    }

    @Test
    fun `analyze file follows a symlinked parent directory to the JDK release file`() {
        runKirc("analyze", "file", image, "/usr/lib/jvm/default-jvm/release").out shouldContain "JAVA_VERSION=\"21.0.5\""
    }

    @Test
    fun `analyze file of a directory fails with a hint to analyze files`() {
        val run = runKirc("analyze", "file", image, "/etc")

        run.status shouldBe 1
        run.stderr shouldContain "/etc is a directory"
        run.stderr shouldContain "kirc analyze files $image /etc"
    }

    @Test
    fun `analyze file of a missing and of a deleted file names the reason`() {
        runKirc("analyze", "file", image, "/nope").stderr shouldContain "/nope: no such file in the image"
        val deleted = runKirc("analyze", "file", image, "/etc/secret")
        deleted.status shouldBe 1
        deleted.stderr shouldContain "deleted in layer 2 by the whiteout /etc/.wh.secret"
    }

    @Test
    fun `analyze file --layer reads one layer, counted from the base or the top or named by digest`(): Unit = runBlocking {
        runKirc("analyze", "file", "--layer", "1", image, "/etc/secret").out shouldBe "hunter2"
        runKirc("analyze", "file", "--layer", "-1", image, "/etc/secret").stderr shouldContain "deleted in layer 2 by the whiteout"
        runKirc("analyze", "file", "--layer", "2", image, "/usr/lib/jvm/default-jvm").stderr shouldContain
            "is a symlink to java-21-openjdk"
        runKirc("analyze", "file", "--layer", "2", image, "/etc/passwd").stderr shouldContain "not in this layer"

        val top = listImageFiles(FsLsRequest(image, "/app/*")).entries.single().layerDigest
        runKirc("analyze", "file", "--layer", top.removePrefix("sha256:").take(12), image, "/app/data.bin").stdout shouldBe
            BINARY_CONTENT
    }

    @Test
    fun `analyze file --max-bytes fails for a larger file instead of printing part of it`() {
        val run = runKirc("analyze", "file", "--max-bytes", "4", image, "/etc/passwd")

        run.status shouldBe 1
        run.out shouldBe ""
        run.stderr shouldContain "more than --max-bytes 4"
    }

    @Test
    fun `analyze files lists the root by default and a directory given without wildcards`() {
        val root = runKirc("analyze", "files", "--depth", "1", "--format", "plain", image).out.lines().filter { it.isNotEmpty() }
        root.map { it.substringAfterLast(' ') } shouldContainExactly listOf("/app", "/bin", "/etc", "/lib", "/usr")
        root.first() shouldStartWith "d"

        val etc = runKirc("analyze", "files", "--format", "plain", image, "/etc").out
        etc shouldContain "-rw-r--r-- "
        etc shouldContain "/etc/passwd"
        etc shouldContain "/etc/nginx"
        (etc.contains("/etc/secret")).shouldBeFalse()
    }

    @Test
    fun `analyze files finds config files at any depth`() {
        val paths =
            runKirc("analyze", "files", "--format", "plain", image, "/etc/**/*.conf").out.lines().filter {
                it.isNotEmpty()
            }.map { it.substringAfterLast(' ') }

        paths shouldContainExactly listOf("/etc/nginx/conf.d/default.conf", "/etc/nginx/nginx.conf", "/etc/ssl/openssl.conf")
    }

    @Test
    fun `analyze files shows symlink targets, lists through symlinked directories and prints the mode`() {
        runKirc("analyze", "files", "--format", "plain", image, "/usr/lib/jvm").out shouldContain
            "/usr/lib/jvm/default-jvm -> java-21-openjdk"
        runKirc("analyze", "files", "--format", "plain", image, "/usr/lib/jvm/default-jvm").out shouldContain
            "/usr/lib/jvm/default-jvm/release"
        runKirc("analyze", "files", "--format", "plain", image, "/bin/busybox").out shouldStartWith "-rwxr-xr-x"
    }

    @Test
    fun `analyze files --layer lists what one layer adds`() {
        val top = runKirc("analyze", "files", "--format", "plain", "--layer", "-1", image, "/**").out
        top shouldContain "/app/data.bin"
        top shouldContain "/usr/lib/jvm/default-jvm -> java-21-openjdk"
        (top.contains("/etc/passwd")).shouldBeFalse()
        runKirc("analyze", "files", "--format", "plain", "--layer", "1", image, "/etc/ssl").out shouldContain "/etc/ssl/openssl.conf"
        runKirc("analyze", "files", "--format", "plain", "--layer", "1", image, "/etc/passwd").out shouldContain "/etc/passwd"
    }

    @Test
    fun `analyze files --json reports layers from 1 and --limit truncates`() {
        val json = Json.parseToJsonElement(runKirc("analyze", "files", "--json", "--limit", "2", image, "/etc/*").out).jsonObject

        json.getValue("entries").jsonArray.size shouldBe 2
        json.getValue("truncated").jsonPrimitive.content shouldBe "true"
        json.getValue("platform").jsonPrimitive.content shouldBe "linux/amd64"
        json.getValue("entries").jsonArray.first().jsonObject.getValue("layer").jsonPrimitive.content shouldBe "1"

        val truncated = runKirc("analyze", "files", "--format", "plain", "--limit", "1", image, "/etc/*")
        truncated.stderr shouldContain "more paths match"
    }

    @Test
    fun `analyze files of a glob without matches says so and of a missing path fails`() {
        runKirc("analyze", "files", "--format", "plain", image, "/etc/*.nothing").stderr shouldContain "no paths match"
        val missing = runKirc("analyze", "files", "--format", "plain", image, "/missing")
        missing.status shouldBe 1
        missing.stderr shouldContain "/missing: no such file in the image"
    }

    @Test
    fun `invalid layer selections are usage errors with the valid range`() {
        val zero = runKirc("analyze", "files", "--format", "plain", "--layer", "0", image)
        zero.status shouldBe 2
        zero.stderr shouldContain "layers count from 1"
        runKirc("analyze", "files", "--format", "plain", "--layer", "3", image).stderr shouldContain
            "layer 3 does not exist: the image has 2 layers"
        runKirc("analyze", "files", "--format", "plain", "--layer", "-3", image).stderr shouldContain
            "1..2 from the base, or -1..-2 from the top"
        runKirc("analyze", "files", "--format", "plain", "--layer", "deadbeef", image).stderr shouldContain
            "no layer has the digest 'deadbeef'"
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
        shouldThrow<InvalidRequestException> { listImageFiles(FsLsRequest(image, limit = -1)) }
        shouldThrow<OperationFailedException> { readImageFile(FsCatRequest(image, "/etc")) }
    }

    @Test
    fun `analyze detects the packages from the layers by default in a rich table`() {
        val run = runKirc("analyze", "packages", image)

        run.status shouldBe 0
        run.out shouldContain "Packages"
        run.out shouldContain "detected from 2 layers"
        run.out shouldContain "Alpine Linux v3.20"
        run.out shouldContain "apk 3"
        run.out shouldContain "jdk 1"
        run.out shouldContain "Packages (4)"
        run.out shouldContain "openjdk (Eclipse Adoptium Temurin)"
        run.out shouldContain "21.0.5+11"
        run.out shouldContain "libssl3"
        run.out shouldContain "3.3.1-r0"
        runKirc("analyze", "packages", image, "nothing-like-it").out shouldContain "no package named like 'nothing-like-it'"
    }

    @Test
    fun `analyze never reads an attached SBOM`() {
        val layout = writeAlpineLayout(dir.resolve("attested"))
        val spdx = checkNotNull(AnalyzeCommandTest::class.java.getResourceAsStream(SPDX_RESOURCE)).use { it.readAllBytes() }
        attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to spdx))

        val plain = runKirc("analyze", "packages", "--format", "plain", "oci:$layout").out
        plain shouldContain "apk libssl3 3.3.1-r0 /lib/apk/db/installed"
        plain shouldContain "apk zlib 1.3.1-r1"
        plain shouldNotContain "alpine-baselayout"
    }

    @Test
    fun `analyze packages --format plain lists one package per line and NAME filters`() {
        val plain = runKirc("analyze", "packages", "--format", "plain", image)
        plain.status shouldBe 0
        plain.out.lines().first() shouldBe "os: Alpine Linux v3.20"
        plain.out shouldContain "apk zlib 1.3.1-r1"

        val filtered = runKirc("analyze", "packages", "--format", "plain", image, "openssl").out
        filtered shouldContain "apk libcrypto3 3.3.1-r0"
        filtered shouldContain "apk libssl3 3.3.1-r0"
        filtered shouldNotContain "zlib"
        runKirc("analyze", "packages", "--format", "plain", image, "nothing-like-it").stderr shouldContain
            "no package named like 'nothing-like-it'"
    }

    @Test
    fun `analyze --json reports the packages as generated and cyclonedx is a document`() {
        val json = Json.parseToJsonElement(runKirc("analyze", "packages", "--json", image, "zlib").out).jsonObject
        json.getValue("packages").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content } shouldContainExactly listOf("zlib")
        json.getValue("source").jsonObject.getValue("kind").jsonPrimitive.content shouldBe "generated"
        json.getValue("source").jsonObject.getValue("description").jsonPrimitive.content shouldContain "detected from the layers"
        json.getValue("query").jsonPrimitive.content shouldBe "zlib"
        json.getValue("matchCount").jsonPrimitive.content shouldBe "1"
        json.getValue("packageCount").jsonPrimitive.content.toInt() shouldBeGreaterThan 1
        json.getValue("platform").jsonPrimitive.content shouldBe "linux/amd64"

        val cdx = Json.parseToJsonElement(runKirc("analyze", "packages", "--format", "cyclonedx", image).out).jsonObject
        cdx.getValue("bomFormat").jsonPrimitive.content shouldBe "CycloneDX"
        cdx.getValue("components").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content } shouldContainExactly
            listOf("alpine", "libssl3", "libcrypto3", "zlib", "openjdk")
        val jdk = cdx.getValue("components").jsonArray.last().jsonObject
        jdk.getValue("cpe").jsonPrimitive.content shouldBe "cpe:2.3:a:oracle:openjdk:21.0.5:*:*:*:*:*:*:*"
        jdk.getValue("purl").jsonPrimitive.content shouldBe "pkg:generic/openjdk@21.0.5%2B11"
    }

    @Test
    fun `analyze files shows a rich table with mode, size, path and link target`() {
        val run = runKirc("analyze", "files", image, "/usr/lib/jvm")

        run.status shouldBe 0
        run.out shouldContain "Files"
        run.out shouldContain "final filesystem"
        run.out shouldContain "Mode"
        run.out shouldContain "lrw-r--r--"
        run.out shouldContain "default-jvm"
        run.out shouldContain "→ java-21-openjdk"

        val layer = runKirc("analyze", "files", "--layer", "1", image, "/etc/*").out
        layer shouldContain "1 only"
        layer shouldContain "/etc/passwd"
        runKirc("analyze", "files", image, "/etc/*.nothing").out shouldContain "no paths match"
        runKirc("analyze", "files", "--limit", "1", image, "/etc/*").out shouldContain "more paths match"
    }

    @Test
    fun `analyze files --sort size lists the largest paths of all matches first`(): Unit = runBlocking {
        val everything = listImageFiles(FsLsRequest(image, "/**", limit = 0))
        everything.truncated.shouldBeFalse()
        everything.entries.map { it.path } shouldBe everything.entries.map { it.path }.sorted()
        val largest = everything.entries.sortedByDescending { it.size }.take(2).map { it.path }

        val json = Json.parseToJsonElement(
            runKirc("analyze", "files", "--json", "--sort", "size", "--limit", "2", image, "/**").out,
        ).jsonObject
        json.getValue("entries").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content } shouldBe largest
        json.getValue("truncated").jsonPrimitive.content shouldBe "true"

        val plain = runKirc("analyze", "files", "--format", "plain", "--sort", "size", "--limit", "2", image, "/**")
        plain.out.lines().first() shouldContain largest.first()
        plain.stderr shouldContain "more paths match"
        val all = runKirc("analyze", "files", "--format", "plain", "--limit", "0", image, "/**").out
        all.lines().count { it.isNotEmpty() } shouldBe everything.entries.size
    }

    @Test
    fun `each analyze subcommand takes only its own options`() {
        fun usage(vararg args: String): String {
            val run = runKirc("analyze", *args)
            run.status shouldBe 2
            return run.stderr
        }
        usage("file", "--format", "plain", image, "/etc/passwd") shouldContain "no such option --format"
        usage("file", "--depth", "1", image, "/etc/passwd") shouldContain "no such option --depth"
        usage("file", image) shouldContain "missing argument <path>"
        usage("packages", "--depth", "2", image) shouldContain "no such option --depth"
        usage("files", "--format", "cyclonedx", image) shouldContain "invalid choice: cyclonedx"
        usage("packages", "--json", "--format", "plain", image) shouldContain "exclude each other"
        usage("files", "--json", "--format", "plain", image) shouldContain "exclude each other"
        usage("files", "--limit", "-1", image)
        usage("files", "--depth", "-1", image)
        usage(image) shouldContain "no such subcommand"
    }

    @Test
    fun `analyze packages --layer detects what one layer installed and file --json describes the file`() {
        runKirc("analyze", "packages", "--layer", "1", "--format", "plain", image).out shouldContain "apk zlib"
        runKirc("analyze", "packages", "--layer", "2", "--format", "plain", image).out shouldNotContain "apk zlib"

        val passwd = Json.parseToJsonElement(runKirc("analyze", "file", "--json", image, "/etc/passwd").out).jsonObject
        passwd.getValue("encoding").jsonPrimitive.content shouldBe "text"
        passwd.getValue("content").jsonPrimitive.content shouldBe PASSWD
        passwd.getValue("layer").jsonPrimitive.content shouldBe "1"
        val binary = Json.parseToJsonElement(runKirc("analyze", "file", "--json", image, "/app/data.bin").out).jsonObject
        binary.getValue("encoding").jsonPrimitive.content shouldBe "base64"
    }

    @Test
    fun `analyze files draws a directory as a tree with owners and directory totals`() {
        val run = runKirc("analyze", "files", image, "/etc")
        run.status shouldBe 0
        run.out shouldContain "Owner"
        run.out shouldContain "0:0"
        run.out shouldContain "├──"
        run.out shouldContain "└──"
        run.out shouldContain "│   └── nginx.conf"
        run.out shouldContain "nginx.conf"

        val shallow = runKirc("analyze", "files", "--depth", "1", "--format", "plain", image, "/etc").out
        shallow shouldContain "/etc/nginx"
        shallow shouldNotContain "/etc/nginx/nginx.conf"
        val deep = runKirc("analyze", "files", "--format", "plain", image, "/etc").out
        deep shouldContain "/etc/nginx/nginx.conf"
    }

    @Test
    fun `a tree lists depth first, sums directories and orders siblings by size`(): Unit = runBlocking {
        val tree = listImageFiles(FsLsRequest(image, "/etc", limit = 0, depth = 0))
        tree.directory shouldBe "/etc"
        val paths = tree.entries.map { it.path }
        paths.indexOf("/etc/nginx/conf.d") shouldBe paths.indexOf("/etc/nginx") + 1
        val nginx = tree.entries.single { it.path == "/etc/nginx" }
        nginx.size shouldBe tree.entries.filter { it.path.startsWith("/etc/nginx/") && it.type == "file" }.sumOf { it.size }

        val shallow = listImageFiles(FsLsRequest(image, "/etc", limit = 0, depth = 1))
        shallow.entries.single { it.path == "/etc/nginx" }.size shouldBe nginx.size
        shallow.entries.none { it.path.startsWith("/etc/nginx/") } shouldBe true

        val bySize = listImageFiles(FsLsRequest(image, "/etc", limit = 0, depth = 1, sort = FsSort.SIZE)).entries.map { it.size }
        bySize shouldBe bySize.sortedDescending()
        listImageFiles(FsLsRequest(image, "/", limit = 0, depth = 0)).entries.map { it.path } shouldContain "/etc/nginx/nginx.conf"
        shouldThrow<InvalidRequestException> { listImageFiles(FsLsRequest(image, depth = -1)) }
    }

    @Test
    fun `a tree limits each directory, counts what it left out and sizes the whole directory`(): Unit = runBlocking {
        val all = listImageFiles(FsLsRequest(image, "/", limit = 0, depth = 0))
        val capped = listImageFiles(FsLsRequest(image, "/", limit = 1, depth = 0))

        capped.totalSize shouldBe all.totalSize
        capped.total shouldBe all.total
        capped.truncated.shouldBeTrue()
        // every directory lists at most one entry; listed + left out = the entries of the directory
        capped.entries.groupBy { it.path.substringBeforeLast('/') }.values.forEach { it.size shouldBe 1 }
        val rootChildren = all.entries.count { it.path.count { c -> c == '/' } == 1 }
        capped.omitted.single { it.directory == "/" }.count shouldBe rootChildren - 1
        all.omitted.shouldBeEmpty()
        all.totalSize shouldBe all.entries.filter { it.type == "file" }.sumOf { it.size }

        val rich = runKirc("analyze", "files", "--limit", "1", image, "/")
        rich.out shouldContain "… ${rootChildren - 1} more"
        rich.out shouldContain "--limit caps the entries listed per directory"
        rich.out shouldContain "(all files below)"
        val plain = runKirc("analyze", "files", "--plain", "--limit", "1", image, "/")
        plain.stderr shouldContain "more entries in"
        Json.parseToJsonElement(runKirc("analyze", "files", "--json", "--limit", "1", image, "/").out).jsonObject
            .getValue("omitted").jsonArray.size shouldBe capped.omitted.size
    }

    @Test
    fun `analyze documents the locations and the types`() {
        val help = runKirc("analyze", "--help").out
        help shouldContain "packages"
        help shouldContain "files"
        val files = runKirc("analyze", "files", "--help").out
        files shouldContain "Locations"
        files shouldContain "--layer"
        files shouldContain "--depth"
        runKirc("analyze", "file", "--help").out shouldContain "--max-bytes"
        runKirc("fs", "ls", image).status shouldBe 2
    }

    private companion object {
        const val SPDX_RESOURCE = "/supplychain/sbom/alpine-3.20-buildkit-spdx.intoto.json"
    }
}
