package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.cli.service.KircConfig
import de.cmdjulian.kirc.cli.service.KircConfigStore
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path

class DiffCommandTest {
    @TempDir
    lateinit var dir: Path

    private val layout: Path by lazy { writeDiffLayout(dir.resolve("layout"), mapOf("a" to IMAGE_A, "b" to IMAGE_B)) }

    private val imageA get() = "oci:$layout:a"
    private val imageB get() = "oci:$layout:b"

    @Test
    fun `--json prints the report of the default types, -t all of every type`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "--json", imageA, imageB)
        code shouldBe 0
        val report = CliJson.decodeFromString(DiffReport.serializer(), out)
        report.identical shouldBe false
        report.types shouldContainExactly listOf("size", "metadata", "packages")
        report.imageA.name shouldBe imageA
        report.imageA.platform shouldBe "linux/amd64"
        // the packages read every layer: the uncompressed sizes are the layer tars, counted
        report.size.shouldNotBeNull().uncompressedExact shouldBe true
        report.size.shouldNotBeNull().uncompressedA shouldBe IMAGE_A.layers.sumOf { it.size.toLong() }
        report.size.shouldNotBeNull().uncompressedB shouldBe IMAGE_B.layers.sumOf { it.size.toLong() }
        report.packages.shouldNotBeNull().packagesA shouldBe 0
        report.files.shouldBeNull()

        val (_, all) = kirc("diff", "--json", "-t", "all", imageA, imageB)
        val full = CliJson.decodeFromString(DiffReport.serializer(), all)
        full.types shouldContainExactly listOf("size", "metadata", "history", "layers", "packages", "files")
        full.files.shouldNotBeNull().added shouldBe 4
        full.size.shouldNotBeNull().uncompressedExact shouldBe true
        full.size.shouldNotBeNull().uncompressedB shouldBe IMAGE_B.layers.sumOf { it.size.toLong() }
        full.files.shouldNotBeNull().entries.map { it.path } shouldContain "/app/data/"
        full.files.shouldNotBeNull().entries.map { it.path } shouldNotContain "/app/data/one"

        val (_, estimated) = kirc("diff", "--json", "-t", "size", imageA, imageB)
        CliJson.decodeFromString(DiffReport.serializer(), estimated).size.shouldNotBeNull().let {
            it.uncompressedExact shouldBe false
            it.uncompressedA shouldBe IMAGE_A.layers.sumOf { layer -> layer.size.toLong() }
            it.unknownLayersA shouldBe 0
        }
        full.layers.shouldNotBeNull().shared shouldBe 1
        full.history.shouldNotBeNull().added shouldBe 1
    }

    @Test
    fun `the report lists every section in the arrow style`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "-t", "all", "--sort", "size", imageA, imageB)
        code shouldBe 0
        out shouldContain "A  oci:"
        out shouldContain "linux/amd64 · 2 layers"
        out shouldContain "══ Size"
        out shouldContain "compressed"
        out shouldContain "══ Metadata  4 changed"
        out shouldContain "~ user"
        out shouldContain "root  →  app"
        out shouldContain "− env.OLD"
        out shouldContain "══ History  −0 +1"
        out shouldContain "USER app"
        out shouldContain "══ Layers  1 shared · −1 +1"
        out shouldContain "══ Packages  0 changed · 0 added · 0 removed"
        out shouldContain "no packages detected"
        out shouldContain "══ Files  +4 −4 ~3"
        // a tree, every changed path drawn
        out shouldContain "Size      Δ  Path"
        out shouldContain "+  3 B         │   ├── data/"
        out shouldContain "+  2 B         │   │   ├── two"
        out shouldContain "− 10 B         │   │   └── doc/"
        out shouldContain "mode -rw-r--r-- → -rw-------"
        out shouldContain "link tool → other"
        out shouldContain "1 file differs in the modification time only"
        // --sort size: the largest change first
        out.indexOf("usr/") shouldBeLessThan out.indexOf("etc/")

        val (_, shallow) = kirc("diff", "-t", "files", "--depth", "1", imageA, imageB)
        shallow shouldContain Regex("""~ 15 B +\+8 B +├── app/ +5 changes below""")
        shallow shouldNotContain "data/"
        val (_, capped) = kirc("diff", "-t", "files", "--limit", "2", imageA, imageB)
        capped shouldContain "├── app/"
        // at most 2 entries per directory, the rest of each counted on a last line of its own
        capped shouldContain "│   ├── data/"
        capped shouldContain "│   └── … 1 more"
        capped shouldContain "└── … 1 more"
        capped shouldContain "--limit 0 all of them"
        kirc("diff", "-t", "files", "--depth", "-1", imageA, imageB).first shouldBe 2
    }

    @Test
    fun `packages are detected from the layers`(): Unit = runBlocking {
        val packages = writeDiffLayout(dir.resolve("packages"), mapOf("a" to PACKAGES_A, "b" to PACKAGES_B))
        val (code, out) = kirc("diff", "oci:$packages:a", "oci:$packages:b")
        withClue(out) { code shouldBe 0 }
        out shouldContain "══ Packages  2 changed · 1 added · 1 removed"
        out shouldContain "OS  Alpine Linux v3.20 → Alpine Linux v3.21"
        out shouldContain "↑ apk  musl"
        out shouldContain "1.2.4-r2  →  1.2.5-r0"
        out shouldContain "↓ apk  busybox"
        out shouldContain "+ npm  is-odd"
        out shouldContain "− apk  tzdata"

        val (_, json) = kirc("diff", "--json", "-t", "packages", "-t", "files", "oci:$packages:a", "oci:$packages:b")
        val report = CliJson.decodeFromString(DiffReport.serializer(), json)
        report.packages.shouldNotBeNull().changed.map { it.direction } shouldContainExactly
            listOf(VersionChange.DOWNGRADED, VersionChange.UPGRADED)
        report.files.shouldNotBeNull().modified shouldBe 2
    }

    @Test
    fun `-t file=PATH prints a unified diff and combines with other types`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "-t", "file=/usr/bin/tool", imageA, imageB)
        withClue(out) { code shouldBe 0 }
        out shouldContain "--- A  $imageA   7 B · layer 1"
        out shouldContain "+++ B  $imageB   14 B · layer 2"
        out shouldContain "@@ -1 +1 @@"
        out shouldContain "-tool-v1"
        out shouldContain "+tool-v2-longer"

        val (_, json) = kirc("diff", "--json", "-t", "file=/app/new.txt", imageA, imageB)
        val file = CliJson.decodeFromString(DiffReport.serializer(), json).fileDiffs.shouldNotBeNull().single()
        file.change shouldBe FileChange.ADDED
        file.diff shouldBe listOf("@@ -0,0 +1 @@", "+new file", "\\ No newline at end of file")

        val (both, combined) = kirc("diff", "-t", "size", "-t", "file=/usr/bin/tool", "-t", "file=/app/new.txt", imageA, imageB)
        withClue(combined) { both shouldBe 0 }
        combined shouldContain "══ Size"
        combined shouldContain "══ File /usr/bin/tool"
        combined shouldContain "══ File /app/new.txt"
        kirc("diff", "-t", "size,files", imageA, imageB).first shouldBe 2
        kirc("diff", "-t", "file=", imageA, imageB).first shouldBe 2
        kirc("diff", "-t", "file=/missing", imageA, imageB).first shouldBe 1
    }

    @Test
    fun `--type narrows the comparison, --limit caps the rows and bad values are usage errors`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "-t", "metadata", "-t", "history", "--limit", "1", imageA, imageB)
        code shouldBe 0
        out shouldContain "══ Metadata  4 changed"
        out shouldContain "… 3 more  (--limit 0 for all, --json for tooling)"
        out shouldNotContain "══ Layers"
        out shouldNotContain "══ Files"
        out shouldNotContain "══ Size"

        kirc("diff", "--type", "tags", imageA, imageB).first shouldBe 2
        kirc("diff", "--limit", "-1", imageA, imageB).first shouldBe 2
        kirc("diff", "--sort", "date", imageA, imageB).first shouldBe 2
        kirc("diff", "--plain", imageA, imageB).first shouldBe 2
    }

    @Test
    fun `identical images say so and read no layer`(): Unit = runBlocking {
        val (code, out) = kirc("diff", imageA, imageA)
        code shouldBe 0
        out shouldContain "The images are identical"
        val (_, json) = kirc("diff", "--json", "-t", "all", imageA, imageA)
        val report = CliJson.decodeFromString(DiffReport.serializer(), json)
        report.files.shouldBeNull()
        report.packages.shouldBeNull()
    }

    @Test
    fun `the entry limit fails the diff`(): Unit = runBlocking {
        val cfg = dir.resolve("diff-limit.json")
        KircConfigStore.save(KircConfig(dive = KircConfig.DiveSettings(maxEntries = 3)), cfg)
        val run = runKirc("--config-file", cfg.toString(), "diff", "-t", "files", imageA, imageB)
        run.status shouldBe 1
        run.stderr shouldContain "--max-entries"
    }

    @Test
    fun `dir layouts and archives are compared too`(): Unit = runBlocking {
        val dirB = dir.resolve("dir-b")
        val archiveA = dir.resolve("a.tar")
        kirc("copy", "-q", imageB, "dir:$dirB").first shouldBe 0
        kirc("copy", "-q", imageA, archiveA.toString()).first shouldBe 0
        val (code, out) = kirc("diff", "--json", "-t", "all", archiveA.toString(), "dir:$dirB")
        withClue(out) { code shouldBe 0 }
        val report = CliJson.decodeFromString(DiffReport.serializer(), out)
        report.files.shouldNotBeNull().removed shouldBe 4
        report.metadata.shouldNotBeNull().map { it.field } shouldContainExactly listOf("user", "env.NEW", "env.OLD", "labels.version")
        report.size.shouldNotBeNull().uncompressedExact shouldBe true
        report.packages.shouldNotBeNull().packagesA shouldBe 0

        val (fileCode, fileOut) = kirc("diff", "-t", "file=/usr/bin/tool", archiveA.toString(), "dir:$dirB")
        withClue(fileOut) { fileCode shouldBe 0 }
        fileOut shouldContain "+tool-v2-longer"
        val (_, sizes) = kirc("diff", "--json", "-t", "size", archiveA.toString(), "dir:$dirB")
        CliJson.decodeFromString(DiffReport.serializer(), sizes).size.shouldNotBeNull().uncompressedA.shouldNotBeNull()
    }

    @Test
    fun `registry images are compared, their layers streamed`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            for ((tag, image) in listOf("a" to IMAGE_A, "b" to IMAGE_B)) {
                val (manifest, config, layers) = encodeImage(image)
                registry.putBlob(REPO, config)
                layers.forEach { registry.putBlob(REPO, it) }
                registry.putManifest(REPO, MediaTypes.OCI_MANIFEST, manifest, tag = tag)
            }
            val progress = ByteArrayOutputStream()
            val command = DiffCommand(
                progressView = { enabled -> TerminalProgress(enabled, out = PrintStream(progress, true, Charsets.UTF_8)) },
            )
            val out = captureStdout {
                command.parse(listOf("--json", "-t", "all", "--insecure", "${registry.authority}/$REPO:a", "${registry.authority}/$REPO:b"))
            }
            val report = CliJson.decodeFromString(DiffReport.serializer(), out)
            report.files.shouldNotBeNull().modified shouldBe 3
            report.packages.shouldNotBeNull()
            report.size.shouldNotBeNull().compressedA shouldBe report.imageA.compressedSizeBytes
            report.imageB.digest shouldContain "sha256:"

            val plain =
                DiffCommand(
                    progressView = { _ ->
                        TerminalProgress(enabled = true, out = PrintStream(progress, true, Charsets.UTF_8), frameMillis = 0L)
                    },
                )
            val text = captureStdout {
                plain.parse(
                    listOf("-t", "size", "-t", "files", "--insecure", "${registry.authority}/$REPO:a", "${registry.authority}/$REPO:b"),
                )
            }
            text shouldContain "══ Files"
            val steps = progress.toString(Charsets.UTF_8)
            steps shouldContain "Resolving ${registry.authority}/$REPO:b"
            steps shouldContain Regex("Reading \\d+ layers? · ")
            steps shouldContain "Comparing the images"
            val estimate = captureStdout {
                DiffCommand().parse(
                    listOf("-q", "-t", "size", "--insecure", "${registry.authority}/$REPO:a", "${registry.authority}/$REPO:b"),
                )
            }
            estimate shouldContain "uncompressed  ~"
            val fileDiff = captureStdout {
                DiffCommand().parse(
                    listOf("-q", "-t", "file=/etc/passwd", "--insecure", "${registry.authority}/$REPO:a", "${registry.authority}/$REPO:b"),
                )
            }
            fileDiff shouldContain "--- A"
        }
    }

    @Test
    fun `a platform selects the image, explicit credentials need one registry`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "--json", "--type", "metadata", "--platform", "linux/amd64", imageA, imageB)
        code shouldBe 0
        CliJson.decodeFromString(DiffReport.serializer(), out).imageB.platform shouldBe "linux/amd64"
        kirc("diff", "--platform", "linux/s390x", imageA, imageB).first shouldBe 1
        kirc("diff", "--platform", "linux/amd64,linux/arm64", imageA, imageB).first shouldBe 2
        kirc("diff", "--creds", "user:secret", "one.invalid/app:1", "two.invalid/app:1").first shouldBe 2
    }

    @Test
    fun `kirc diff --help is one sentence with examples, the guard flags hidden`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "--help")
        code shouldBe 0
        out shouldContain "Compare two images."
        out shouldContain Regex("""kirc diff app:1\.0 app:1\.1 -t file=/etc/passwd +Unified diff of one file""")
        out shouldContain "--type"
        out shouldContain "--limit"
        out shouldNotContain "--max-entries"
        out shouldNotContain "--max-path-length"
        out shouldNotContain "--plain"
    }

    private suspend fun kirc(vararg args: String): Pair<Int, String> {
        var code = 0
        val out = captureStdout { code = runCli(arrayOf(*args), PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8)) }
        return code to out
    }

    private suspend fun captureStdout(block: suspend () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
            block()
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8).trim()
    }

    private companion object {
        const val REPO = "diff/app"
    }
}
