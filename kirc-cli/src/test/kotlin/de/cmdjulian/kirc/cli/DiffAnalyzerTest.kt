package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.DiffSelection
import de.cmdjulian.kirc.cli.service.DiffSide
import de.cmdjulian.kirc.cli.service.DiffType
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.LayerBlobs
import de.cmdjulian.kirc.cli.service.compareImages
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Healthcheck
import de.cmdjulian.kirc.model.History
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.SortedMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class DiffAnalyzerTest {
    private fun entries(tar: ByteArray): List<TarFileEntry> = readTarEntries(ByteArrayInputStream(tar))

    private fun filesystem(vararg layers: ByteArray): SortedMap<String, TarFileEntry> = finalFilesystem(layers.map(::entries))

    private fun tree(a: List<ByteArray>, b: List<ByteArray>): DiffNode =
        buildFileDiffTree(filesystem(*a.toTypedArray()), filesystem(*b.toTypedArray()))

    @Test
    fun `the file diff finds added, removed and modified paths and rolls up directories`() {
        val files = summarizeFiles(tree(IMAGE_A.layers, IMAGE_B.layers))

        files.added shouldBe 4
        files.removed shouldBe 4
        files.modified shouldBe 3
        files.mtimeOnly shouldBe 1
        val byPath = files.entries.associateBy { it.path }
        byPath.keys shouldContainExactlyInAnyOrder listOf(
            "/app/data/",
            "/app/new.txt",
            "/app/old.txt",
            "/etc/passwd",
            "/usr/bin/link",
            "/usr/bin/tool",
            "/usr/share/doc/",
        )
        byPath.getValue("/app/data/").let {
            it.change shouldBe FileChange.ADDED
            it.type shouldBe "dir"
            it.entries shouldBe 3
            it.sizeB shouldBe 3
            it.sizeA.shouldBeNull()
        }
        byPath.getValue("/usr/share/doc/").let {
            it.change shouldBe FileChange.REMOVED
            it.sizeA shouldBe 10
            it.delta shouldBe -10
        }
        byPath.getValue("/usr/bin/tool").let {
            it.change shouldBe FileChange.MODIFIED
            it.changed shouldContainExactly listOf("size")
            it.delta shouldBe 7
        }
        byPath.getValue("/etc/passwd").let {
            it.changed shouldContainExactly listOf("mode")
            it.modeA shouldBe "-rw-r--r--"
            it.modeB shouldBe "-rw-------"
        }
        byPath.getValue("/usr/bin/link").let {
            it.changed shouldContainExactly listOf("link")
            it.linkA shouldBe "tool"
            it.linkB shouldBe "other"
        }
        files.addedBytes shouldBe 11
        files.removedBytes shouldBe 13
        files.delta shouldBe files.sizeB - files.sizeA
    }

    @Test
    fun `the diff tree rolls up sizes and changes into directories`() {
        val root = tree(IMAGE_A.layers, IMAGE_B.layers)
        root.change shouldBe FileChange.MODIFIED
        val app = findNode(root, "app").shouldNotBeNull()
        app.change shouldBe FileChange.MODIFIED
        app.changed.shouldBeEmpty()
        findNode(root, "app/keep.txt").shouldNotBeNull().let {
            it.change shouldBe FileChange.UNCHANGED
            it.mtimeOnly shouldBe true
        }
        findNode(root, "etc/os-release").shouldNotBeNull().change shouldBe FileChange.UNCHANGED
        findNode(root, "nope").shouldBeNull()
        displayPath(app) shouldBe "/app/"
    }

    @Test
    fun `an opaque directory removes what A had below it, a type change is a modification`() {
        val a = listOf(tarOf(dir("var/cache"), file("var/cache/x", "xx"), file("var/cache/y", "y"), file("opt", "file")))
        val b = listOf(a[0], tarOf(dir("var/cache"), opaque("var/cache"), file("var/cache/z", "zzz"), dir("opt"), file("opt/inner", "i")))
        val files = summarizeFiles(tree(a, b))
        val byPath = files.entries.associateBy { it.path }
        byPath.getValue("/var/cache/x").change shouldBe FileChange.REMOVED
        byPath.getValue("/var/cache/y").change shouldBe FileChange.REMOVED
        byPath.getValue("/var/cache/z").change shouldBe FileChange.ADDED
        byPath.getValue("/opt/").let {
            it.change shouldBe FileChange.MODIFIED
            it.changed shouldContainExactly listOf("type", "mode")
        }
        byPath.getValue("/opt/inner").change shouldBe FileChange.ADDED
    }

    @Test
    fun `a path prefix narrows the file diff, an unknown one is empty`() {
        val root = tree(IMAGE_A.layers, IMAGE_B.layers)
        val app = summarizeFiles(root, "/app/")
        app.entries.map { it.path } shouldContainExactlyInAnyOrder listOf("/app/data/", "/app/new.txt", "/app/old.txt")
        app.added shouldBe 4
        app.removed shouldBe 1
        app.modified shouldBe 0
        summarizeFiles(root, "/usr/share/doc").removed shouldBe 3
        summarizeFiles(root, "/missing").entries.shouldBeEmpty()
    }

    @Test
    fun `a same-size content change is a modification, not an mtime-only change`() {
        fun hashed(tar: ByteArray) = readTarEntries(ByteArrayInputStream(tar), hashContent = true)
        val a = finalFilesystem(listOf(hashed(tarOf(file("etc/ssh/sshd_config", "PermitRootLogin no", mtime = 1)))))
        val b = finalFilesystem(listOf(hashed(tarOf(file("etc/ssh/sshd_config", "PermitRootLogin ok", mtime = 1)))))
        val files = summarizeFiles(buildFileDiffTree(a, b))

        files.modified shouldBe 1
        files.mtimeOnly shouldBe 0
        files.entries.single().path shouldBe "/etc/ssh/sshd_config"

        val sameContent = finalFilesystem(listOf(hashed(tarOf(file("etc/ssh/sshd_config", "PermitRootLogin no", mtime = 2)))))
        summarizeFiles(buildFileDiffTree(a, sameContent)).let {
            it.modified shouldBe 0
            it.mtimeOnly shouldBe 1
        }
    }

    @Test
    fun `identical filesystems have no changes`() {
        val files = summarizeFiles(tree(IMAGE_A.layers, IMAGE_A.layers))
        files.entries.shouldBeEmpty()
        files.added shouldBe 0
        files.delta shouldBe 0
    }

    @Test
    fun `metadata differences are listed per field, env and labels per key`() {
        val a = ImageConfig(
            architecture = "amd64",
            os = "linux",
            created = "2024-01-01",
            config = ContainerConfig(
                user = "root",
                env = listOf("PATH=/bin", "OLD=1"),
                labels = mapOf("v" to "1"),
                exposedPorts = setOf("80/tcp"),
                entrypoint = listOf("/init"),
                healthcheck = Healthcheck(listOf("CMD", "true"), interval = 30_000_000_000, retries = 3),
            ),
        )
        val b = a.copy(
            architecture = "arm64",
            variant = "v8",
            created = "2024-02-01",
            config = a.config!!.copy(
                user = "app",
                env = listOf("PATH=/bin", "NEW=2"),
                labels = mapOf("v" to "2"),
                exposedPorts = setOf("80/tcp", "443/tcp"),
                volumes = setOf("/data"),
                workingDir = "/srv",
                stopSignal = "SIGTERM",
                healthcheck = null,
                onBuild = listOf("RUN x"),
            ),
        )
        diffMetadata(a, b) shouldContainExactly listOf(
            MetadataChange("platform", "linux/amd64", "linux/arm64/v8"),
            MetadataChange("created", "2024-01-01", "2024-02-01"),
            MetadataChange("user", "root", "app"),
            MetadataChange("workingDir", null, "/srv"),
            MetadataChange("env.NEW", null, "2"),
            MetadataChange("env.OLD", "1", null),
            MetadataChange("labels.v", "1", "2"),
            MetadataChange("exposedPorts", "80/tcp", "443/tcp, 80/tcp"),
            MetadataChange("volumes", null, "/data"),
            MetadataChange("stopSignal", null, "SIGTERM"),
            MetadataChange("healthcheck", "[\"CMD\", \"true\"] interval=30s retries=3", null),
            MetadataChange("onBuild", null, "[\"RUN x\"]"),
        )
        diffMetadata(a, a).shouldBeEmpty()
    }

    @Test
    fun `layers are compared by digest and side by side by position`() {
        val (manifestA, configA) = parsed(IMAGE_A)
        val (manifestB, configB) = parsed(IMAGE_B.copy(layers = IMAGE_B.layers + tarOf(file("extra"))))
        val layers = diffLayers(manifestA, configA, manifestB, configB)
        layers.shared shouldBe 1
        layers.onlyA shouldBe 1
        layers.onlyB shouldBe 2
        // side by side by position: the shared base, the changed app layer, a layer only B has
        layers.rows.map { it.change } shouldContainExactly listOf(FileChange.UNCHANGED, FileChange.MODIFIED, FileChange.ADDED)
        layers.rows.map { it.index } shouldContainExactly listOf(1, 2, 3)
        layers.rows[0].digestA shouldBe layers.rows[0].digestB
        layers.rows[1].commandA shouldBe "COPY app"
        layers.rows[1].commandB shouldBe "COPY app"
        layers.rows[2].digestA.shouldBeNull()
        layers.rows[2].sizeB shouldBe manifestB.layers[2].size
        layers.rows[2].commandB shouldBe "(layer 2)"
        diffLayers(manifestB, configB, manifestA, configA).rows.last().change shouldBe FileChange.REMOVED
        layers.delta shouldBe layers.sizeB - layers.sizeA
        layers.sharedBytes shouldBe manifestA.layers[0].size
    }

    @Test
    fun `the history diff matches steps by command, ignoring times and whitespace`() {
        fun config(vararg steps: String) = ImageConfig(history = steps.map { History(created = "t$it", createdBy = it) })
        val history = diffHistory(
            config("FROM base", "RUN   apt-get update", "RUN old", "COPY . /app", "CMD run"),
            config("FROM base", "RUN apt-get update", "RUN new", "COPY . /app", "EXPOSE 80", "CMD run"),
        )
        history.stepsA shouldBe 5
        history.stepsB shouldBe 6
        history.added shouldBe 2
        history.removed shouldBe 1
        history.steps.map { it.change to it.command } shouldContainExactly listOf(
            FileChange.UNCHANGED to "FROM base",
            FileChange.UNCHANGED to "RUN apt-get update",
            FileChange.REMOVED to "RUN old",
            FileChange.ADDED to "RUN new",
            FileChange.UNCHANGED to "COPY . /app",
            FileChange.ADDED to "EXPOSE 80",
            FileChange.UNCHANGED to "CMD run",
        )
        history.steps[2].indexA shouldBe 3
        history.steps[3].indexB shouldBe 3
        diffHistory(config("A"), config()).steps.map { it.change } shouldContainExactly listOf(FileChange.REMOVED)
    }

    @Test
    fun `a layer both images share is read once`(): Unit = runBlocking {
        val reads = AtomicInteger()
        val a = side("a", IMAGE_A, reads)
        val b = side("b", IMAGE_B, reads)
        val diff = compareImages(a, b, DiffType.ALL - DiffType.PACKAGES - DiffType.SIZE)
        reads.get() shouldBe 3
        diff.report.identical shouldBe false
        diff.report.types shouldContainExactly listOf("metadata", "history", "layers", "files")
        diff.report.files.shouldNotBeNull().added shouldBe 4
        diff.report.metadata.shouldNotBeNull().map { it.field } shouldContainExactly listOf("user", "env.NEW", "env.OLD", "labels.version")
        diff.report.history.shouldNotBeNull().added shouldBe 1
        diff.fileTree.shouldNotBeNull()
    }

    @Test
    fun `identical images and types without files read no layer`(): Unit = runBlocking {
        val reads = AtomicInteger()
        val identical = compareImages(side("a", IMAGE_A, reads), side("a2", IMAGE_A, reads), DiffType.ALL)
        identical.report.identical shouldBe true
        identical.report.files.shouldBeNull()
        identical.fileTree.shouldBeNull()
        identical.report.metadata.shouldNotBeNull().shouldBeEmpty()

        val metadataOnly = compareImages(side("a", IMAGE_A, reads), side("b", IMAGE_B, reads), DiffType.WITHOUT_LAYERS)
        metadataOnly.report.files.shouldBeNull()
        metadataOnly.report.packages.shouldBeNull()
        metadataOnly.report.layers.shouldNotBeNull().shared shouldBe 1
        // the size estimate reads only the gzip trailers
        metadataOnly.report.size.shouldNotBeNull().uncompressedA shouldBe IMAGE_A.layers.sumOf { it.size.toLong() }
        reads.get() shouldBe 0
    }

    @Test
    fun `a depth cap sums the changes below a directory into its entry, the counts stay per path`() {
        val root = tree(IMAGE_A.layers, IMAGE_B.layers)
        val shallow = summarizeFiles(root, maxDepth = 1)
        shallow.entries.map { it.path } shouldContainExactlyInAnyOrder listOf("/app/", "/etc/", "/usr/")
        shallow.entries.associateBy { it.path }.let { byPath ->
            byPath.getValue("/app/").entries shouldBe 5
            byPath.getValue("/app/").changed shouldContainExactly listOf(CHILDREN_CHANGED)
            byPath.getValue("/usr/").entries shouldBe 5
            byPath.getValue("/etc/").entries shouldBe 1
        }
        listOf(shallow.added, shallow.removed, shallow.modified) shouldContainExactly listOf(4, 4, 3)
        summarizeFiles(root, "/usr", maxDepth = 1).entries.map { it.path } shouldContainExactlyInAnyOrder listOf("/usr/bin/", "/usr/share/")
        summarizeFiles(root, maxDepth = 3).entries.map { it.path } shouldContainExactlyInAnyOrder
            summarizeFiles(root).entries.map { it.path }
    }

    @Test
    fun `the changed entries list every changed path with its owner, also inside added directories`() {
        val entries = changedEntries(tree(IMAGE_A.layers, IMAGE_B.layers)).associateBy { it.path }
        entries.keys shouldContainExactlyInAnyOrder listOf(
            "/app/", "/app/new.txt", "/app/data/", "/app/data/one", "/app/data/two", "/app/old.txt",
            "/etc/", "/etc/passwd",
            "/usr/", "/usr/bin/", "/usr/bin/tool", "/usr/bin/link", "/usr/share/", "/usr/share/doc/", "/usr/share/doc/a.txt",
            "/usr/share/doc/b.txt",
        )
        entries.getValue("/app/").changed.shouldBeEmpty()
        entries.getValue("/app/data/one").owner shouldBe "0:0"
        entries.getValue("/app/data/").entries shouldBe 3
    }

    @Test
    fun `layers read to their end give exact uncompressed sizes, estimates retry and leave out what fails`(): Unit = runBlocking {
        val tars = IMAGE_A.layers.sumOf { it.size.toLong() }
        val tried = ConcurrentHashMap.newKeySet<Digest>()
        // every range request fails: the packages read the layers anyway, their sizes are counted
        val counted = compareImages(flaky("a", IMAGE_A) { true }, flaky("b", IMAGE_B) { true }, DiffType.DEFAULT).report.size
        counted.shouldNotBeNull().uncompressedExact shouldBe true
        counted.uncompressedA shouldBe tars
        counted.uncompressedB shouldBe IMAGE_B.layers.sumOf { it.size.toLong() }
        val files = setOf(DiffType.SIZE, DiffType.FILES)
        compareImages(flaky("a", IMAGE_A) { true }, flaky("b", IMAGE_B) { true }, files).report.size.shouldNotBeNull().let {
            it.uncompressedExact shouldBe true
            it.uncompressedA shouldBe tars
        }

        // the first request of each layer fails: tried again
        val retried = compareImages(
            flaky("a", IMAGE_A) { tried.add(it) },
            flaky("b", IMAGE_B) { false },
            setOf(DiffType.SIZE),
        ).report.size.shouldNotBeNull()
        retried.uncompressedA shouldBe tars
        retried.unknownLayersA shouldBe 0
        retried.uncompressedExact shouldBe false

        // the base layer's requests always fail: the other layers are summed, the base counted as unknown
        val base = encodeImage(IMAGE_A).third.first()
        val partial = compareImages(
            flaky("a", IMAGE_A) { it == Digest.of(base) },
            flaky("b", IMAGE_B) { false },
            setOf(DiffType.SIZE),
        ).report.size.shouldNotBeNull()
        partial.uncompressedA shouldBe IMAGE_A.layers[1].size.toLong()
        partial.unknownLayersA shouldBe 1
        partial.unknownLayersB shouldBe 0
        partial.unknownReason shouldBe "range request failed"
    }

    @Test
    fun `diff selections parse one id, all or file=PATH per value`() {
        DiffSelection.parse(listOf("files", "metadata")).types shouldBe setOf(DiffType.FILES, DiffType.METADATA)
        DiffSelection.parse(listOf("layers", "all")).types shouldBe DiffType.ALL
        DiffSelection.parse(emptyList()).isEmpty() shouldBe true
        val mixed = DiffSelection.parse(listOf("size", "file=/etc/passwd", "FILE=/a,b", "file=/etc/passwd"))
        mixed.types shouldBe setOf(DiffType.SIZE)
        mixed.files shouldBe listOf("/etc/passwd", "/a,b")
        mixed.isEmpty() shouldBe false
        shouldThrow<InvalidRequestException> { DiffSelection.parse(listOf("size,packages")) }
        shouldThrow<InvalidRequestException> { DiffSelection.parse(listOf("file=")) }
        shouldThrow<InvalidRequestException> { DiffSelection.parse(listOf("tags")) }
        DiffType.DEFAULT shouldBe setOf(DiffType.SIZE, DiffType.METADATA, DiffType.PACKAGES)
    }

    private fun parsed(image: TestImage): Pair<ImageManifest, ImageConfig> {
        val (manifest, config, _) = encodeImage(image)
        return ImageManifest.parse(manifest) to ImageConfig.parse(config)
    }

    /** A side of [image] whose range requests of a layer fail when [fails] says so. */
    private fun flaky(name: String, image: TestImage, fails: (Digest) -> Boolean): DiffSide {
        val side = testDiffSide(name, image)
        val blobs = object : LayerBlobs {
            override fun open(layer: Descriptor) = side.blobs.open(layer)

            override fun range(layer: Descriptor, offset: Long, length: Int): ByteArray {
                if (fails(layer.digest)) throw IOException("range request failed")
                return side.blobs.range(layer, offset, length)
            }
        }
        return DiffSide(side.name, side.manifestDescriptor, side.manifest, side.config, blobs)
    }

    /** A side of [image] whose blobs count each whole layer read in [reads]. */
    private fun side(name: String, image: TestImage, reads: AtomicInteger): DiffSide = testDiffSide(name, image) { reads.incrementAndGet() }
}
