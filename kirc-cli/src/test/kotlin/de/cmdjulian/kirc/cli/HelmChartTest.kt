package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.HELM_CHART_MEDIA_TYPE
import de.cmdjulian.kirc.cli.service.HELM_CONFIG_MEDIA_TYPE
import de.cmdjulian.kirc.cli.service.HELM_PROVENANCE_MEDIA_TYPE
import de.cmdjulian.kirc.cli.service.KircConfig
import de.cmdjulian.kirc.cli.service.KircConfigStore
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name

/** A Helm chart as `helm push` stores it: no title annotations, the name and version only in the config. */
class HelmChartTest {
    @TempDir
    lateinit var dir: Path

    private val chart = "chart-tgz".encodeToByteArray()
    private val provenance = "-----BEGIN PGP SIGNED MESSAGE-----".encodeToByteArray()

    private fun MiniRegistry.pushChart(tag: String, config: String, withProvenance: Boolean = true) {
        val layers = listOfNotNull(
            putBlob("charts/podinfo", HELM_CHART_MEDIA_TYPE, chart),
            if (withProvenance) putBlob("charts/podinfo", HELM_PROVENANCE_MEDIA_TYPE, provenance) else null,
        )
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            putBlob("charts/podinfo", HELM_CONFIG_MEDIA_TYPE, config.encodeToByteArray()),
            layers,
        ).encode()
        putManifest("charts/podinfo", tag, MediaTypes.OCI_MANIFEST, manifest)
    }

    private fun files(directory: Path): List<String> = Files.list(directory).use { files -> files.toList().map { it.name } }

    @Test
    fun `artifact pull names a Helm chart and its provenance like helm package does`() {
        MiniRegistry().use { registry ->
            registry.pushChart("6.7.1", """{"name":"podinfo","version":"6.7.1","apiVersion":"v2"}""")
            val out = dir.resolve("out")
            val cfg = dir.resolve("config.json")
            KircConfigStore.save(KircConfig(cache = KircConfig.CacheSettings(dir = dir.resolve("cache").toString())), cfg)

            val run =
                runKirc(
                    "--config-file",
                    cfg.toString(),
                    "artifact",
                    "pull",
                    "--insecure",
                    "${registry.authority}/charts/podinfo:6.7.1",
                    "$out",
                )

            withClue(run.stderr) { run.status shouldBe 0 }
            files(out) shouldContainExactlyInAnyOrder listOf("podinfo-6.7.1.tgz", "podinfo-6.7.1.tgz.prov")
            Files.readAllBytes(out.resolve("podinfo-6.7.1.tgz")) shouldBe chart
            Files.readAllBytes(out.resolve("podinfo-6.7.1.tgz.prov")) shouldBe provenance
            // permissions like any file the user creates there (the umask), not the 0600 of a temp file
            val probe = Files.createFile(dir.resolve("probe"))
            Files.getPosixFilePermissions(out.resolve("podinfo-6.7.1.tgz")) shouldBe Files.getPosixFilePermissions(probe)
        }
    }

    @Test
    fun `a chart name or version that is no safe file name falls back to the digest`() {
        MiniRegistry().use { registry ->
            val hostile = listOf(
                """{"name":"../evil","version":"1.0.0"}""",
                """{"name":"podinfo","version":"1.0/../../x"}""",
                """{"name":"..","version":"1"}""",
                """{"name":"pod\u0007info","version":"1"}""",
                """{"name":"podinfo"}""",
                """{"name":"podinfo","version":1}""",
                "not json",
            )
            hostile.forEachIndexed { i, config ->
                registry.pushChart("bad$i", config, withProvenance = false)
                val out = dir.resolve("out$i")

                val run = runKirc("artifact", "pull", "--insecure", "--no-cache", "${registry.authority}/charts/podinfo:bad$i", "$out")

                withClue("$config: ${run.stderr}") {
                    run.status shouldBe 0
                    files(out) shouldBe listOf(Digest.of(chart).hex.take(SHORT_DIGEST))
                }
            }
        }
    }

    @Test
    fun `ls shows the kind of a chart instead of an empty platform`() {
        MiniRegistry().use { registry ->
            registry.pushChart("6.7.1", """{"name":"podinfo","version":"6.7.1"}""")

            val table = runKirc("ls", "--insecure", "--no-cache", "${registry.authority}/charts/podinfo")

            withClue(table.stderr) { table.status shouldBe 0 }
            table.out shouldContain "helm"
            table.out shouldNotContain " / "
            val json = runKirc("ls", "--insecure", "--json", "${registry.authority}/charts/podinfo")
            json.out shouldContain "6.7.1"
            json.out shouldNotContain "\"/\""
        }
    }

    private companion object {
        const val SHORT_DIGEST = 12
    }
}
