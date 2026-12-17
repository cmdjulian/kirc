package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.CopyOperation
import de.cmdjulian.kirc.cli.service.CopyRequest
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Write commands print a one-line receipt on stdout when it is not a terminal; `--quiet` suppresses it. */
class ReceiptTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `copy, sync, tag and delete print one receipt line each and nothing with --quiet`() {
        MiniRegistry().use { registry ->
            val source = pushLayout(registry, writeAlpineLayout(dir.resolve("alpine")), "team/app", "v1")
            val repo = "${registry.authority}/team/app"

            val copy = runKirc("copy", "--src-insecure", "--dest-insecure", source, "$repo:copy")
            copy.status shouldBe 0
            copy.out shouldMatch Regex("Copied $source -> $repo:copy \\(1 manifest, \\d+ blobs, .+ transferred\\)\n")

            val quiet = runKirc("copy", "-q", "--src-insecure", "--dest-insecure", source, "$repo:quiet")
            quiet.status shouldBe 0
            quiet.out shouldBe ""
            runKirc("-q", "copy", "--src-insecure", "--dest-insecure", source, "$repo:quiet").out shouldBe ""

            val layout = dir.resolve("mirror")
            val sync = runKirc("sync", "--src-insecure", repo, "oci:$layout", "--tag-regex", "^v1$")
            sync.status shouldBe 0
            sync.out shouldMatch Regex("Synced 1 tag from $repo to oci:$layout \\(1 manifest, \\d+ blobs, .+ transferred\\)\n")
            runKirc("sync", "-q", "--src-insecure", repo, "oci:$layout", "--tag-regex", "^v1$").out shouldBe ""

            val tag = runKirc("tag", "--insecure", source, "v2")
            tag.status shouldBe 0
            tag.out shouldMatch Regex("$repo:v2@sha256:[0-9a-f]{64}\n")
            runKirc("-q", "tag", "--insecure", source, "v3").out shouldBe ""
            // -q works after every command, not only the global one
            runKirc("tag", "-q", "--insecure", source, "v4").out shouldBe ""
            runKirc("inspect", "-q", "--insecure", "--json", "$repo:v3").status shouldBe 0
            runKirc("delete", "--quiet", "--insecure", "$repo:v4").out shouldBe ""

            val delete = runKirc("delete", "--insecure", "$repo:copy")
            delete.status shouldBe 0
            delete.out shouldMatch Regex("Deleted $repo:copy \\(sha256:[0-9a-f]{64}\\)\n")
            runKirc("-q", "delete", "--insecure", "$repo:quiet").out shouldBe ""
        }
    }

    @Test
    fun `an archive written to stdout carries no receipt`() {
        val layout = writeAlpineLayout(dir.resolve("layout"))
        val operation = CopyOperation()
        operation.prepare(CopyRequest(source = "oci:$layout", destination = "-")).writesArchiveToStdout.shouldBeTrue()
        operation.prepare(CopyRequest(source = "oci:$layout", destination = "oci:${dir.resolve("out")}")).writesArchiveToStdout
            .shouldBeFalse()
    }

    @Test
    fun `receipt lines count manifests, blobs and tags in the singular and plural`() {
        copyReceiptLine(CopyOutput("a", "b", "transferred", manifests = 1, blobs = 1, transferredBytes = 0)) shouldBe
            "Copied a -> b (1 manifest, 1 blob, 0 B transferred)"
        copyReceiptLine(CopyOutput("a", "oci:/x", "pulled", manifests = 2, blobs = 5, transferredBytes = 2048)) shouldBe
            "Pulled a -> oci:/x (2 manifests, 5 blobs, 2.0 KiB transferred)"
        syncReceiptLine(SyncOutput("a", "b", tags = emptyList())) shouldBe
            "Synced 0 tags from a to b (0 manifests, 0 blobs, 0 B transferred)"
        deleteReceiptLine(DeleteOutput("a:1", "docker", deleted = true)) shouldBe "Deleted a:1"
        deleteReceiptLine(DeleteOutput("app", "docker-daemon", deleted = true)) shouldBe "Deleted app (docker-daemon)"
        deleteReceiptLine(
            DeleteOutput("r/a:1", "docker", deleted = true, digest = "sha256:abc", method = "digest", deletedTags = listOf("1", "latest")),
        ) shouldBe "Deleted r/a:1 (sha256:abc); with its tags 1, latest"
    }
}
