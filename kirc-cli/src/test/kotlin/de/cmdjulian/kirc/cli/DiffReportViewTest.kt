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

    @Test
    fun `a long package name wraps above its row, so the version columns stay aligned`() {
        val long = "go.opentelemetry.io/contrib/instrumentation/google.golang.org/grpc/otelgrpc"
        val packages = PackagesDiff(
            packagesA = 2,
            packagesB = 2,
            changed = listOf(
                PackageChange("golang", long, "v0.46.1", "v0.60.0", VersionChange.UPGRADED),
                PackageChange("golang", "golang.org/x/crypto", "v0.24.0", "v0.52.0", VersionChange.UPGRADED),
            ),
        )
        val lines = render(report(packages = packages), width = 120).lines()
        val versionRows = lines.filter { "→" in it }
        versionRows.map { it.indexOf("→") }.distinct().size shouldBe 1
        val start = lines.indexOfFirst { "go.opentelemetry.io/" in it }
        val column = lines[start].indexOf("go.opentelemetry.io/")
        lines.subList(start, lines.indexOfFirst { "v0.46.1" in it } + 1).joinToString("") { it.drop(column).substringBefore(" ") } shouldBe
            long
        lines.forEach { (it.length <= 120) shouldBe true }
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
    fun `files are drawn as a tree under a legend and column headers, sizes in front, siblings sorted`() {
        files.sortedBy(DiffSort.NAME).entries.map { it.path } shouldContainExactly listOf("/etc/passwd", "/frontend/mopy", "/lib/apk/")
        files.sortedBy(DiffSort.SIZE).entries.map { it.path } shouldContainExactly listOf("/frontend/mopy", "/lib/apk/", "/etc/passwd")

        val byName = render(report(files = files))
        byName shouldContain "══ Files  +1 −10 ~1 · 15.3 MiB → 17.2 MiB (+1.9 MiB)"
        byName shouldContain "  + added  − removed  ~ modified   Size: in B (in A when removed), Δ = B − A\n" +
            "        Size          Δ  Path            Changes\n" +
            "  " + "─".repeat(98) + "\n"
        val tree = byName.lines().filter { "──" in it && "───" !in it }
        tree shouldContainExactly listOf(
            "  ~    702 B     −498 B  ├── etc/",
            "  ~    702 B     −498 B  │   └── passwd  mode -rw-r--r-- → -rw------- · owner 0:0 → 1:1",
            "  ~ 16.2 MiB  +16.2 MiB  ├── frontend/",
            "  + 16.2 MiB             │   └── mopy",
            "  ~      0 B   −2.9 KiB  └── lib/",
            "  −  2.9 KiB                 └── apk/    9 entries",
        )
        byName shouldContain "2 files differ in the modification time only"
        byName shouldNotContain "--limit N"

        val bySize = render(report(files = files), tree = FileTreeOptions(sort = DiffSort.SIZE)).lines().filter { "── " in it }
        bySize.map { it.substringAfter("── ").substringBefore(' ') } shouldContainExactly
            listOf("frontend/", "mopy", "lib/", "apk/", "etc/", "passwd")
    }

    @Test
    fun `the tree is capped by --depth, and --limit lists at most N entries per directory`() {
        val shallow = render(report(files = files), tree = FileTreeOptions(depth = 1)).lines().filter { "── " in it }
        shallow shouldContainExactly listOf(
            "  ~    702 B     −498 B  ├── etc/       1 change below",
            "  ~ 16.2 MiB  +16.2 MiB  ├── frontend/  1 change below",
            "  ~      0 B   −2.9 KiB  └── lib/       10 changes below",
        )
        val limited = render(report(files = files), limit = 1)
        limited.lines().filter { "── " in it } shouldContainExactly listOf(
            "  ~ 702 B  −498 B  ├── etc/",
            "  ~ 702 B  −498 B  │   └── passwd  mode -rw-r--r-- → -rw------- · owner 0:0 → 1:1",
            "                   └── … 2 more    11 changes",
        )
        limited shouldContain "… --limit N lists N entries per directory, --limit 0 all of them; --json for tooling"
        render(report(files = files), limit = 0).lines().count { "── " in it } shouldBe 6
        render(report(files = files.copy(entries = emptyList()))) shouldContain "no differences"
    }

    @Test
    fun `the per-directory limit cuts each directory with a last more line, an empty directory is named`() {
        fun entry(path: String, change: FileChange, size: Long, entries: Int? = null) = FileDiffEntry(
            path,
            change,
            if (path.endsWith("/")) "dir" else "file",
            sizeA = size.takeIf { change != FileChange.ADDED },
            sizeB = size.takeIf { change != FileChange.REMOVED },
            delta = 0,
            entries = entries,
        )
        val all = listOf(
            entry("/bin/", FileChange.REMOVED, 0),
            entry("/etc/", FileChange.MODIFIED, 30),
            entry("/etc/a", FileChange.ADDED, 10),
            entry("/etc/b", FileChange.ADDED, 10),
            entry("/etc/c", FileChange.ADDED, 10),
            entry("/usr/", FileChange.ADDED, 5, entries = 4),
        )
        val rows = fileTreeRows(all, limit = 2)
        rows.map { it.prefix + it.name } shouldContainExactly
            listOf("├── bin/", "├── etc/", "│   ├── a", "│   ├── b", "│   └── … 1 more", "└── … 1 more")
        rows.last().moreChanges shouldBe 4
        rows[4].more shouldBe 1
        val text = render(report(files = files), limit = 2, tree = FileTreeOptions(entries = all))
        text shouldContain Regex("""− +0 B +├── bin/ +empty""")
        text shouldContain Regex("""└── … 1 more +4 changes""")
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
        fun shape(rows: List<FileTreeRow>) = rows.map { "${it.entry?.change?.name?.first()} ${it.prefix}${it.name}" }
        shape(fileTreeRows(all)) shouldContainExactly listOf(
            "M └── app/",
            "A     └── lib/",
            "A         ├── x/",
            "A         │   └── y.so",
            "A         └── z",
        )
        shape(fileTreeRows(all, maxDepth = 2)) shouldContainExactly listOf("M └── app/", "A     └── lib/")
        val capped = render(report(files = files), tree = FileTreeOptions(entries = all, depth = 2)).lines().filter { "── " in it }
        capped.size shouldBe 2
        capped[1] shouldContain "3 entries"
    }

    @Test
    fun `a changed symlink shows the part of its targets that differs`() {
        linkChange("/usr/share/postgresql/16/man/man7/ABORT.7.gz", "/usr/share/postgresql/17/man/man7/ABORT.7.gz") shouldBe
            "link …/16/man/man7/ABORT.7.gz → …/17/man/man7/ABORT.7.gz"
        linkChange("busybox", "toybox") shouldBe "link busybox → toybox"
        linkChange("/a/x", "/a/y") shouldBe "link /a/x → /a/y"
        linkChange(null, "x") shouldBe "link (none) → x"
    }

    @Test
    fun `on a narrow terminal the changes follow the names and are cut at the edge`() {
        val links = listOf(
            FileDiffEntry("/etc/", FileChange.MODIFIED, "dir", 0, 0, 0),
            FileDiffEntry(
                "/etc/alternatives/ABORT.7.gz",
                FileChange.MODIFIED,
                "symlink",
                0,
                0,
                0,
                changed = listOf("link"),
                linkA = "/usr/share/postgresql/16/man/man7/ABORT.7.gz",
                linkB = "/usr/share/postgresql/17/man/man7/ABORT.7.gz",
            ),
        )
        val lines = render(report(files = files), width = 60, tree = FileTreeOptions(entries = links)).lines()
        lines.all { it.length <= 60 } shouldBe true
        lines.single { "ABORT" in it } shouldContain Regex("""ABORT\.7\.gz  link …/16/man/man7/ABORT.*…$""")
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
