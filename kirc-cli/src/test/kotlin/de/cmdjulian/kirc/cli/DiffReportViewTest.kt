package de.cmdjulian.kirc.cli

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

class DiffReportViewTest {
    private val imageA = DiffImageInfo("app:1.0", "sha256:" + "a".repeat(64), "linux/amd64", 3, 6_000_000)
    private val imageB = DiffImageInfo("app:1.1", "sha256:" + "b".repeat(64), "linux/amd64", 1, 6_700_000)

    private fun report(
        size: SizeDiff? = null,
        metadata: List<MetadataChange>? = null,
        packages: PackagesDiff? = null,
        files: FilesDiff? = null,
        layers: LayersDiff? = null,
        history: HistoryDiff? = null,
    ) = DiffReport(imageA, imageB, identical = false, types = emptyList(), size, metadata, history, layers, packages, files)

    private fun render(report: DiffReport, limit: Int = DEFAULT_DIFF_ROWS, width: Int = 100, tree: FileTreeOptions = FileTreeOptions()) =
        renderDiff(report, ReportView(testTerminal(width)), limit, tree)

    @Test
    fun `the header names both images, the size section shows the change in arrows and percent`() {
        val text = render(report(size = SizeDiff(6_000_000, 6_700_000, 16_000_000, 18_000_000)))
        text.lines()[0] shouldBe "  A  app:1.0  linux/amd64 · 3 layers · 5.7 MiB  aaaaaaaaaaaa"
        text.lines()[1] shouldBe "  B  app:1.1  linux/amd64 · 1 layer · 6.4 MiB   bbbbbbbbbbbb"
        text shouldContain "compressed      5.7 MiB  →    6.4 MiB  +683.6 KiB  (+11.7%)"
        text shouldContain "uncompressed  ~15.3 MiB  →  ~17.2 MiB    +1.9 MiB  (+12.5%)"

        val exact = render(report(size = SizeDiff(10, 5, 100, 50, uncompressedExact = true)))
        exact shouldContain "uncompressed  100 B  →  50 B  −50 B  (−50.0%)"
        render(report(size = SizeDiff(0, 5))) shouldContain "uncompressed  unknown"
    }

    @Test
    fun `a partial uncompressed size names the layers left out and why, without a delta`() {
        val partial = render(
            report(
                size = SizeDiff(6_000_000, 6_700_000, 6_400_000, 18_000_000, unknownLayersA = 1, unknownReason = "range request failed"),
            ),
        )
        partial shouldContain "uncompressed  ~6.1 MiB  →  ~17.2 MiB  (1 layer of A unknown: range request failed)"
        val both = render(report(size = SizeDiff(1, 2, null, 7, unknownLayersA = 2, unknownLayersB = 1, unknownReason = "x")))
        both shouldContain "unknown  →  ~7 B  (2 layers of A, 1 layer of B unknown: x)"
    }

    @Test
    fun `metadata rows show A and B, long values below the field, the rest counted`() {
        val changes = listOf(
            MetadataChange("user", "65532", "65534:65534"),
            MetadataChange("env.TZ", null, "Europe/Berlin"),
            MetadataChange("env.SSL_CERT_FILE", "/etc/ssl/certs/ca-certificates.crt", null),
            MetadataChange("env.PATH", "/a".repeat(40), "/b".repeat(40)),
            MetadataChange("labels.version", "1", "2"),
        )
        val text = render(report(metadata = changes), limit = 4)
        text shouldContain "══ Metadata  5 changed"
        text shouldContain "~ user               65532                               →  65534:65534"
        text shouldContain "+ env.TZ                                                    Europe/Berlin"
        text shouldContain "− env.SSL_CERT_FILE  /etc/ssl/certs/ca-certificates.crt"
        text shouldContain "~ env.PATH\n    A /a/a"
        text shouldContain "    B /b/b"
        text shouldContain "… 1 more  (--limit 0 for all, --json for tooling)"
        text shouldNotContain "labels.version"
        render(report(metadata = changes), limit = 0) shouldContain "labels.version"
        render(report(metadata = emptyList())) shouldContain "no differences"
    }

    @Test
    fun `packages show the OS change, version arrows and capped groups`() {
        val packages = PackagesDiff(
            packagesA = 5,
            packagesB = 3,
            osA = "Alpine Linux edge",
            osB = null,
            changed = listOf(
                PackageChange("golang", "github.com/moby/buildkit", "v0.11.3", "v0.14.1", VersionChange.UPGRADED),
                PackageChange("npm", "left-pad", "2.0", "1.0", VersionChange.DOWNGRADED),
                PackageChange("deb", "codename", "focal", "jammy", VersionChange.CHANGED),
            ),
            added = listOf(PackageVersion("golang", "github.com/containerd/errdefs", "v0.1.0")),
            removed = listOf(PackageVersion("apk", "tzdata", "2022f-r1"), PackageVersion("apk", "musl", "1.2.3")),
            notes = listOf("A: something was capped"),
        )
        val text = render(report(packages = packages), limit = 2)
        text shouldContain "══ Packages  3 changed · 1 added · 2 removed"
        text shouldContain "OS  Alpine Linux edge → none  (2 apk packages removed)"
        text shouldContain "↑ golang  github.com/moby/buildkit"
        text shouldContain "v0.11.3  →  v0.14.1"
        text shouldContain "↓ npm     left-pad"
        text shouldNotContain "codename"
        text shouldContain "… 1 more changed"
        text shouldContain "+ golang  github.com/containerd/errdefs  v0.1.0"
        text shouldContain "− apk     tzdata"
        text shouldContain "! A: something was capped"
        render(report(packages = PackagesDiff(4, 4, "Debian 12", "Debian 12"))) shouldContain "no differences (4 packages)"
    }

    private val treeEntries = listOf(
        FileDiffEntry("/frontend/mopy", FileChange.ADDED, "file", sizeB = 17_000_000, delta = 17_000_000, owner = "65534:65534"),
        FileDiffEntry("/lib/apk/", FileChange.REMOVED, "dir", sizeA = 3_000, delta = -3_000, entries = 10, owner = "0:0"),
        FileDiffEntry(
            "/etc/passwd",
            FileChange.MODIFIED,
            "file",
            sizeA = 1_200,
            sizeB = 702,
            delta = -498,
            changed = listOf("size", "mode", "owner"),
            modeA = "-rw-r--r--",
            modeB = "-rw-------",
            ownerA = "0:0",
            ownerB = "1:1",
            owner = "1:1",
        ),
    )
    private val files = FilesDiff(16_000_000, 18_000_000, 2_000_000, 1, 10, 1, 2, 17_000_000, 3_000, treeEntries)

    @Test
    fun `files are drawn as a tree, directories with the totals of their changes, siblings sorted`() {
        files.sortedBy(DiffSort.NAME).entries.map { it.path } shouldContainExactly listOf("/etc/passwd", "/frontend/mopy", "/lib/apk/")
        files.sortedBy(DiffSort.SIZE).entries.map { it.path } shouldContainExactly listOf("/frontend/mopy", "/lib/apk/", "/etc/passwd")

        val byName = render(report(files = files))
        byName shouldContain "══ Files  +1 −10 ~1 · 15.3 MiB → 17.2 MiB (+1.9 MiB)"
        val tree = byName.lines().filter { "──" in it }
        tree shouldContainExactly listOf(
            "  ~ ├── etc/        1.2 KiB → 702 B     −498 B",
            "  ~ │   └── passwd  1.2 KiB → 702 B     −498 B  0:0 → 1:1    mode -rw-r--r-- → -rw-------",
            "  ~ ├── frontend/    0 B → 16.2 MiB  +16.2 MiB",
            "  + │   └── mopy           16.2 MiB             65534:65534",
            "  ~ └── lib/          2.9 KiB → 0 B   −2.9 KiB",
            "  −     └── apk/            2.9 KiB             0:0          9 entries",
        )
        byName shouldContain "2 files differ in the modification time only"

        val bySize = render(report(files = files), tree = FileTreeOptions(sort = DiffSort.SIZE)).lines().filter { "──" in it }
        bySize.map { it.substringAfter("── ").substringBefore(' ') } shouldContainExactly
            listOf("frontend/", "mopy", "lib/", "apk/", "etc/", "passwd")
    }

    @Test
    fun `the tree is capped by --depth and --limit`() {
        val shallow = render(report(files = files), tree = FileTreeOptions(depth = 1)).lines().filter { "──" in it }
        shallow shouldContainExactly listOf(
            "  ~ ├── etc/       1.2 KiB → 702 B     −498 B  1 change below",
            "  ~ ├── frontend/   0 B → 16.2 MiB  +16.2 MiB  1 change below",
            "  ~ └── lib/         2.9 KiB → 0 B   −2.9 KiB  10 changes below",
        )
        val limited = render(report(files = files), limit = 2)
        limited.lines().count { "──" in it } shouldBe 2
        limited shouldContain "… 4 more  (--limit 0 for all, --json for tooling)"
        render(report(files = files.copy(entries = emptyList()))) shouldContain "no differences"
    }

    @Test
    fun `the tree draws every changed path the file tree holds, deeper ones summed at the depth cap`() {
        fun entry(path: String, change: FileChange, a: Long?, b: Long?, entries: Int? = null) =
            FileDiffEntry(path, change, if (path.endsWith("/")) "dir" else "file", a, b, (b ?: 0) - (a ?: 0), entries, owner = "0:0")
        val all = listOf(
            entry("/app/", FileChange.MODIFIED, 10, 40),
            entry("/app/lib/", FileChange.ADDED, null, 30, entries = 3),
            entry("/app/lib/x/", FileChange.ADDED, null, 20, entries = 2),
            entry("/app/lib/x/y.so", FileChange.ADDED, null, 20),
            entry("/app/lib/z", FileChange.ADDED, null, 10),
        )
        val shape = Regex("^  (.) ([│├└─ ]*)(\\S+)")
        fun shape(lines: List<String>) = lines.map { line -> shape.find(line)!!.destructured.let { (m, p, n) -> "$m $p$n" } }
        val deep = render(report(files = files), tree = FileTreeOptions(entries = all)).lines().filter { "──" in it }
        shape(deep) shouldContainExactly listOf(
            "~ └── app/",
            "+     └── lib/",
            "+         ├── x/",
            "+         │   └── y.so",
            "+         └── z",
        )
        val capped = render(report(files = files), tree = FileTreeOptions(entries = all, depth = 2)).lines().filter { "──" in it }
        shape(capped) shouldContainExactly listOf("~ └── app/", "+     └── lib/")
        capped[1] shouldContain "3 entries"
    }

    @Test
    fun `an added or removed symlink shows its target instead of a size`() {
        val links = listOf(
            FileDiffEntry("/bin/", FileChange.MODIFIED, "dir", 0, 0, 0),
            FileDiffEntry("/bin/sh", FileChange.ADDED, "symlink", null, 0, 0, linkB = "busybox"),
            FileDiffEntry("/bin/vi", FileChange.REMOVED, "symlink", 0, null, 0, linkA = "busybox"),
        )
        val text = render(report(files = files), tree = FileTreeOptions(entries = links))
        text shouldContain Regex("sh\\s+→ busybox")
        text shouldContain Regex("vi\\s+→ busybox")
        text.lines().filter { "busybox" in it }.forEach { it shouldNotContain " B " }
    }

    @Test
    fun `layers side by side and the changed history steps`() {
        val layers = LayersDiff(
            sizeA = 30,
            sizeB = 25,
            delta = -5,
            shared = 1,
            sharedBytes = 10,
            onlyA = 2,
            onlyB = 1,
            rows = listOf(
                LayerDiffRow(
                    1,
                    FileChange.UNCHANGED,
                    "sha256:" + "1".repeat(64),
                    10,
                    "ADD base",
                    "sha256:" + "1".repeat(64),
                    10,
                    "ADD base",
                ),
                LayerDiffRow(
                    2,
                    FileChange.MODIFIED,
                    "sha256:" + "2".repeat(64),
                    10,
                    "COPY app",
                    "sha256:" + "3".repeat(64),
                    15,
                    "COPY app2",
                ),
                LayerDiffRow(3, FileChange.REMOVED, "sha256:" + "4".repeat(64), 10, "RUN x"),
            ),
        )
        val history = HistoryDiff(
            stepsA = 3,
            stepsB = 3,
            added = 1,
            removed = 1,
            steps = listOf(
                HistoryLine(FileChange.UNCHANGED, 1, 1, "ADD base"),
                HistoryLine(FileChange.REMOVED, indexA = 2, command = "RUN apk add curl"),
                HistoryLine(FileChange.ADDED, indexB = 2, command = "USER app"),
            ),
        )
        val text = render(report(layers = layers, history = history))
        text shouldContain "══ Layers  1 shared · −2 +1"
        text shouldContain "= #1  111111111111 10 B                        ADD base"
        text shouldContain "~ #2  222222222222 10 B  →  333333333333 15 B  COPY app2"
        text shouldContain "− #3  444444444444 10 B                        RUN x"
        text shouldContain "══ History  −1 +1"
        text shouldContain "− #2  RUN apk add curl"
        text shouldContain "+ #2  USER app"
        text shouldNotContain "ADD base\n  +"
    }

    @Test
    fun `identical images say so, image strings are sanitized`() {
        val identical = DiffReport(imageA.copy(name = "evil\u001b[2J"), imageA, identical = true, types = listOf("size"))
        val text = render(identical)
        text shouldContain "✔ The images are identical"
        text shouldContain "evil\\x1b[2J"
        sizeChange(1024, 512) shouldBe "1.0 KiB → 512 B (−512 B)"
        signedBytes(0) shouldBe "±0 B"
    }
}
