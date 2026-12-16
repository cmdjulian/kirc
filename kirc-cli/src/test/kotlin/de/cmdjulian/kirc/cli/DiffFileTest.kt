package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.cli.service.compareImages
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.Collections
import java.util.HexFormat

class DiffFileTest {
    private val base = tarOf(dir("etc"), file("etc/passwd", "root:x:0:0\nbin:x:1:1\n"), file("etc/hostname", "box\n"))

    private fun image(vararg upper: TarItem) = TestImage(listOf(base, tarOf(file("marker", upper.size.toString()), *upper)))

    private fun compare(a: TestImage, b: TestImage, path: String, opened: MutableList<String> = Collections.synchronizedList(ArrayList())) =
        runBlocking {
            val sideA = testDiffSide("a", a) { opened += "a" }
            val sideB = testDiffSide("b", b) { opened += "b" }
            compareImages(sideA, sideB, emptySet(), paths = listOf(path)).report
        }

    @Test
    fun `a text file gets a unified diff and only the layers down to it are read`() {
        val opened: MutableList<String> = Collections.synchronizedList(ArrayList())
        val report = compare(image(), image(file("etc/passwd", "root:x:0:0\napp:x:2:2\n")), "/etc/passwd", opened)
        val file = report.fileDiffs.shouldNotBeNull().single()
        file.change shouldBe FileChange.MODIFIED
        file.a.shouldNotBeNull().layer shouldBe 1
        file.b.shouldNotBeNull().layer shouldBe 2
        file.b.shouldNotBeNull().size shouldBe 21
        file.diff shouldBe listOf("@@ -1,2 +1,2 @@", " root:x:0:0", "-bin:x:1:1", "+app:x:2:2")
        report.types shouldBe emptyList()
        // B's top layer has the file: its base layer is never opened
        opened.count { it == "b" } shouldBe 1

        val text = renderDiff(report, ReportView(testTerminal()))
        text shouldContain "--- A  a   21 B · layer 1"
        text shouldContain "+++ B  b   21 B · layer 2"
        text shouldContain "-bin:x:1:1"
    }

    @Test
    fun `the same content is identical, a symlink is followed`() {
        val same = compare(image(), image(file("other", "x")), "/etc/hostname").fileDiffs.shouldNotBeNull().single()
        same.change shouldBe FileChange.UNCHANGED
        same.diff.shouldBeNull()
        same.a.shouldNotBeNull().sha256 shouldBe sha256("box\n")

        val linked = compare(image(), image(symlink("etc/hostname", "/etc/passwd")), "/etc/hostname").fileDiffs.shouldNotBeNull().single()
        linked.b.shouldNotBeNull().resolvedPath shouldBe "/etc/passwd"
        linked.change shouldBe FileChange.MODIFIED
        renderDiff(compare(image(), image(file("other", "x")), "/etc/hostname"), ReportView(testTerminal())) shouldContain
            "identical content"
    }

    @Test
    fun `a binary file is compared by size and sha256`() {
        val report = compare(image(file("bin/tool", "ELF\u0000one")), image(file("bin/tool", "ELF\u0000two!")), "/bin/tool")
        val file = report.fileDiffs.shouldNotBeNull().single()
        file.binary shouldBe true
        file.diff.shouldBeNull()
        file.a.shouldNotBeNull().sha256 shouldBe sha256("ELF\u0000one")
        file.b.shouldNotBeNull().size shouldBe 8
        val text =
            renderDiff(
                compare(image(file("bin/tool", "ELF\u0000one")), image(file("bin/tool", "ELF\u0000two!")), "/bin/tool"),
                ReportView(testTerminal()),
            )
        text shouldContain "binary file, compared by size and SHA-256"
        text shouldContain "sha256  ${sha256("ELF\u0000one").take(16)}"
    }

    @Test
    fun `a file larger than 1 MiB is hashed from its layer`() {
        val large = "x".repeat((1 shl 20) + 10)
        val file = compare(image(file("data", large)), image(file("data", large + "y")), "/data").fileDiffs.shouldNotBeNull().single()
        file.tooLarge shouldBe true
        file.binary shouldBe false
        file.diff.shouldBeNull()
        file.a.shouldNotBeNull().sha256 shouldBe sha256(large)
        file.b.shouldNotBeNull().sha256 shouldBe sha256(large + "y")
        renderDiff(compare(image(file("data", large)), image(file("data", large + "y")), "/data"), ReportView(testTerminal())) shouldContain
            "larger than 1 MiB"
    }

    @Test
    fun `a path one image lacks is added or removed, none at all fails`() {
        val added = compare(image(), image(file("etc/new.conf", "on\n")), "/etc/new.conf").fileDiffs.shouldNotBeNull().single()
        added.change shouldBe FileChange.ADDED
        added.missingA.shouldNotBeNull()
        added.diff shouldBe listOf("@@ -0,0 +1 @@", "+on")
        renderDiff(compare(image(), image(file("etc/new.conf", "on\n")), "/etc/new.conf"), ReportView(testTerminal())) shouldContain
            "--- A  a   (missing:"

        val removed = compare(image(file("etc/new.conf", "on\n")), image(), "/etc/new.conf").fileDiffs.shouldNotBeNull().single()
        removed.change shouldBe FileChange.REMOVED
        removed.missingB.shouldNotBeNull()

        val error = shouldThrow<OperationFailedException> { compare(image(), image(file("other", "x")), "/nope") }
        error.message shouldContain "/nope is no file in either image"
        shouldThrow<OperationFailedException> { compare(image(), image(file("other", "x")), "/etc") }.message shouldContain "a directory"
    }

    @Test
    fun `identical images read nothing`() {
        val opened: MutableList<String> = Collections.synchronizedList(ArrayList())
        val report = compare(image(), image(), "/etc/passwd", opened)
        report.identical shouldBe true
        report.fileDiffs.shouldBeNull()
        opened shouldContainExactly emptyList()
        renderDiff(report, ReportView(testTerminal())) shouldContain "✔ The images are identical (same manifest digest)"
    }

    private fun sha256(text: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
}
