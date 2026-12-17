package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/** The layers table of `inspect`: the command column gets the room, other columns go first on a narrow terminal. */
class LayerHistoryTableTest {
    private val command = "RUN /bin/sh -c set -eux; apt-get update; apt-get install -y --no-install-recommends curl " +
        "ca-certificates gnupg lsb-release tzdata locales fontconfig; rm -rf /var/lib/apt/lists/*; echo done with the " +
        "packages and their configuration for the runtime image of this application"

    private val data = InspectViewData(
        repository = "example/app",
        reference = "example/app:1",
        digest = "sha256:" + "a".repeat(64),
        selectedManifestDigest = "sha256:" + "a".repeat(64),
        isIndex = false,
        mediaType = MediaTypes.OCI_MANIFEST,
        configDigest = "sha256:" + "b".repeat(64),
        configSizeBytes = 1,
        architecture = "amd64",
        os = "linux",
        platformSelection = "auto-selected",
        created = "",
        totalSizeBytes = 3_000,
        layers = listOf(
            LayerRow(1, "sha256:" + "c".repeat(64), MediaTypes.OCI_LAYER_TAR_GZIP, 2_000),
            LayerRow(2, "sha256:" + "d".repeat(64), MediaTypes.OCI_LAYER_TAR_GZIP, 1_000),
        ),
        history = listOf(
            HistoryRow(1, "2026-01-01T00:00:00.123456Z", false, "ADD rootfs.tar.xz /"),
            HistoryRow(2, "2026-01-01T00:00:00Z", true, "ENV PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin"),
            HistoryRow(3, "2026-01-01T00:00:00Z", false, command),
        ),
        repoTags = emptyList(),
        platforms = emptyList(),
        labels = emptyMap(),
        annotations = emptyMap(),
        env = emptyList(),
        entrypoint = emptyList(),
        cmd = emptyList(),
        workingDir = null,
        user = null,
        exposedPorts = emptyList(),
    )

    private fun render(width: Int, wide: Boolean = false): Pair<LayerHistoryTable, List<String>> {
        val table = layerHistoryTable(data, wide, width)
        val terminal = Terminal(ansiLevel = AnsiLevel.NONE, width = width, height = 40, interactive = false)
        return table to terminal.render(table.widget).lines().map { it.trimEnd() }
    }

    @Test
    fun `a wide terminal shows every column and the command in at most three lines`() {
        val (table, lines) = render(200)
        table.columns shouldContainExactly listOf("Step", "Created", "Layer", "Digest", "Size", "Share", "Distribution", "Command")
        lines[2] shouldContain Regex("""1 +2026-01-01 00:00:00Z +#1 +cccccccccccc +2\.0 KiB +66\.7% +█{13}░{7} +ADD rootfs\.tar\.xz /""")
        lines.filter { it.isNotEmpty() }.all { it.length <= 200 } shouldBe true
        // the empty-layer step has no layer
        lines[3] shouldContain Regex("""2 .* - +- +- +- +░{20} +ENV PATH=""")
        table.cut shouldBe false
    }

    @Test
    fun `a narrow terminal leaves out distribution, created and share before the command gets too little room`() {
        val (table, lines) = render(120)
        table.columns shouldContainExactly listOf("Step", "Layer", "Digest", "Size", "Share", "Command")
        lines.all { it.length <= 120 } shouldBe true
        // words are not cut: every line of the command starts at a word
        lines.drop(4).filter { it.isNotBlank() }.forEach { it.trim().first().isWhitespace() shouldBe false }

        val (narrow, narrowLines) = render(80)
        narrow.columns shouldContainExactly listOf("Step", "Layer", "Digest", "Size", "Command")
        narrowLines.all { it.length <= 80 } shouldBe true
        narrow.cut shouldBe true
        narrowLines.joinToString("\n") shouldContain "…"
    }

    @Test
    fun `--wide prints a long command in full`() {
        val (table, lines) = render(80, wide = true)
        table.cut shouldBe false
        val text = lines.joinToString(" ") { it.trim() }
        text shouldContain "runtime image of this application"
        text shouldNotContain "…"
    }
}
