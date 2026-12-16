package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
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
    fun `--json prints the report of all types`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "--json", imageA, imageB)
        code shouldBe 0
        val report = CliJson.decodeFromString(DiffReport.serializer(), out)
        report.identical shouldBe false
        report.types shouldContainExactly listOf("metadata", "layers", "history", "files")
        report.imageA.name shouldBe imageA
        report.imageA.platform shouldBe "linux/amd64"
        report.files.shouldNotBeNull().added shouldBe 4
        report.layers.shouldNotBeNull().shared shouldBe 1
        report.history.shouldNotBeNull().added shouldBe 1
    }

    @Test
    fun `without a terminal the plain report lists every section like container-diff`(): Unit = runBlocking {
        val (code, out) = kirc("diff", imageA, imageB)
        code shouldBe 0
        out shouldContain "Image A: $imageA (linux/amd64, 2 layers"
        out shouldContain "-----Metadata-----"
        out shouldContain "env.OLD"
        out shouldContain "(none)"
        out shouldContain "-----Layers-----"
        out shouldContain "Shared layers: 1"
        out shouldContain "Layers only in A:"
        out shouldContain "COPY app"
        out shouldContain "-----History-----"
        out shouldContain "+ USER app"
        out shouldContain "-----Files-----"
        out shouldContain "These entries have been added to B:"
        out shouldContain "/app/data/ (2 entries)"
        out shouldContain "These entries have been deleted from A:"
        out shouldContain "/usr/share/doc/ (2 entries)"
        out shouldContain "These entries have been changed between A and B:"
        out shouldContain "mode -rw-r--r-- → -rw-------"
        out shouldContain "link tool → other"
        out shouldContain "1 with a new mtime only"
    }

    @Test
    fun `--type narrows the comparison and an unknown type is a usage error`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "--plain", "-t", "metadata,history", imageA, imageB)
        code shouldBe 0
        out shouldContain "-----Metadata-----"
        out shouldNotContain "-----Layers-----"
        out shouldNotContain "-----Files-----"

        kirc("diff", "--type", "packages", imageA, imageB).first shouldBe 2
        kirc("diff", "--plain", "--json", imageA, imageB).first shouldBe 2
        kirc("diff", "--parallelism", "0", imageA, imageB).first shouldBe 2
    }

    @Test
    fun `identical images say so and read no layer`(): Unit = runBlocking {
        val (code, out) = kirc("diff", imageA, imageA)
        code shouldBe 0
        out shouldContain "The images are identical"
        val (_, json) = kirc("diff", "--json", imageA, imageA)
        CliJson.decodeFromString(DiffReport.serializer(), json).files.shouldBeNull()
    }

    @Test
    fun `the entry limit fails the diff`(): Unit = runBlocking {
        kirc("diff", "--max-entries", "3", imageA, imageB).first shouldBe 1
        val error = shouldThrow<CliExecutionError> { DiffCommand().parse(listOf("--max-entries", "3", imageA, imageB)) }
        error.message shouldContain "--max-entries"
    }

    @Test
    fun `on a terminal the explorer gets the diff`(): Unit = runBlocking {
        var explored: ImageDiff? = null
        val command =
            DiffCommand(progressRenderer = { ProgressRenderer(true) }, interactiveTerminal = { true }, explore = { explored = it })
        captureStdout { command.parse(listOf(imageA, imageB)) }
        explored.shouldNotBeNull().fileTree.shouldNotBeNull()

        explored = null
        val plain = DiffCommand(interactiveTerminal = { true }, explore = { explored = it })
        captureStdout { plain.parse(listOf("--ci", "-q", imageA, imageB)) } shouldContain "-----Files-----"
        explored.shouldBeNull()
        shouldThrow<UsageError> { DiffCommand().parse(listOf("--ci", "--json", imageA, imageB)) }
    }

    @Test
    fun `dir layouts and archives are compared too`(): Unit = runBlocking {
        val dirB = dir.resolve("dir-b")
        val archiveA = dir.resolve("a.tar")
        kirc("copy", "-q", imageB, "dir:$dirB").first shouldBe 0
        kirc("copy", "-q", imageA, archiveA.toString()).first shouldBe 0
        val (code, out) = kirc("diff", "--json", archiveA.toString(), "dir:$dirB")
        withClue(out) { code shouldBe 0 }
        val report = CliJson.decodeFromString(DiffReport.serializer(), out)
        report.files.shouldNotBeNull().removed shouldBe 4
        report.metadata.shouldNotBeNull().map { it.field } shouldContainExactly listOf("user", "env.NEW", "env.OLD", "labels.version")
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
                progressRenderer = { quiet -> ProgressRenderer(quiet, console = false, out = PrintStream(progress, true, Charsets.UTF_8)) },
            )
            val out = captureStdout {
                command.parse(listOf("--json", "--insecure", "${registry.authority}/$REPO:a", "${registry.authority}/$REPO:b"))
            }
            val report = CliJson.decodeFromString(DiffReport.serializer(), out)
            report.files.shouldNotBeNull().modified shouldBe 3
            report.imageB.digest shouldContain "sha256:"

            val plain =
                DiffCommand(
                    progressRenderer = { quiet ->
                        ProgressRenderer(quiet, console = false, out = PrintStream(progress, true, Charsets.UTF_8))
                    },
                )
            captureStdout { plain.parse(listOf("--plain", "--insecure", "${registry.authority}/$REPO:a", "${registry.authority}/$REPO:b")) }
            progress.toString(Charsets.UTF_8) shouldContain "read layer"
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
    fun `kirc diff --help names the types and the locations`(): Unit = runBlocking {
        val (code, out) = kirc("diff", "--help")
        code shouldBe 0
        out shouldContain "container-diff"
        out shouldContain "docker-daemon:"
        out shouldContain "--type"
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
