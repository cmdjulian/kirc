package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.DiskBlobCache
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** `kirc cache ls` and `kirc cache prune`, and the layer-reading commands filling the cache. */
@Timeout(120)
class CacheCommandTest {
    @TempDir
    lateinit var dir: Path

    private val cacheDir: String get() = dir.resolve("cache").toString()

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `an empty cache lists nothing, as text and as JSON`() {
        val text = runKirc("cache", "ls", "--cache-dir", cacheDir)
        text.status shouldBe 0
        text.out shouldContain "══ Blob cache"
        text.out shouldContain "Used          ${"░".repeat(24)} 0 B of 10.0 GiB (0%)"
        text.out shouldContain "Blobs         0\n"
        text.out shouldContain "Limit         10.0 GiB"
        text.out shouldNotContain "Largest blobs"

        val output = json(runKirc("cache", "ls", "--json", "--cache-dir", cacheDir).out)
        output["blobs"]!!.jsonPrimitive.long shouldBe 0
        output["limit"]!!.jsonPrimitive.long shouldBe (10L shl 30)
        output["path"]!!.jsonPrimitive.content shouldBe cacheDir
    }

    @Test
    fun `layer reads of analyze, diff and dive fill the cache, prune empties it`() {
        MiniRegistry().use { registry ->
            val a = pushLayout(registry, writeAlpineLayout(dir.resolve("a")), "cache/app", "a")
            val b = pushLayout(registry, writeTestLayout(dir.resolve("b")) { layer { file("b.txt", "b") } }, "cache/app", "b")

            runKirc("analyze", "files", "--insecure", "--cache-dir", cacheDir, "--format", "plain", a).status shouldBe 0
            json(runKirc("cache", "ls", "--json", "--cache-dir", cacheDir).out)["blobs"]!!.jsonPrimitive.long shouldBe 3

            runKirc("diff", "--insecure", "--cache-dir", cacheDir, "--json", "-t", "all", a, b).status shouldBe 0
            val reads = registry.blobReads
            runKirc("diff", "--insecure", "--cache-dir", cacheDir, "--json", "-t", "size", a, b).status shouldBe 0
            runKirc("dive", "--insecure", "--cache-dir", cacheDir, "--ci", a).status shouldBe 0
            // the configs the platform resolution reads come from the cache too: nothing is downloaded
            registry.blobReads - reads shouldBe 0

            val listed = runKirc("cache", "ls", "--cache-dir", cacheDir).out
            // b's config and layer joined
            listed shouldContain "Blobs         5 · last used"
            listed shouldContain "══ Blobs (5)"

            val receipt = runKirc("cache", "prune", "--cache-dir", cacheDir).out
            receipt shouldContain "Removed       0 blobs · 0 B"
            receipt shouldContain Regex("""Before +█░+ 3\.\d KiB of 10\.0 GiB \(0%\) · 5 blobs""")
            receipt shouldContain Regex("""After +█░+ 3\.\d KiB of 10\.0 GiB \(0%\) · 5 blobs""")
            val pruned = json(runKirc("cache", "prune", "--all", "--json", "--cache-dir", cacheDir).out)
            pruned["removed"]!!.jsonPrimitive.long shouldBe 5
            pruned["blobs"]!!.jsonPrimitive.long shouldBe 0
            pruned["blobsBefore"]!!.jsonPrimitive.long shouldBe 5
            DiskBlobCache(Path.of(cacheDir)).stats().count shouldBe 0
        }
    }

    @Test
    fun `--no-cache neither reads nor adds blobs`() {
        MiniRegistry().use { registry ->
            val a = pushLayout(registry, writeAlpineLayout(dir.resolve("a")), "nocache/app", "a")
            runKirc("analyze", "file", "--insecure", "--cache-dir", cacheDir, a, "/etc/passwd").out shouldBe PASSWD
            val reads = registry.blobReads

            runKirc("analyze", "file", "--insecure", "--no-cache", "--cache-dir", cacheDir, a, "/etc/passwd").out shouldBe PASSWD
            registry.blobReads shouldBe reads + 3
            runKirc("analyze", "file", "--insecure", "--no-cache", "--cache-dir", dir.resolve("other").toString(), a, "/etc/passwd")
            DiskBlobCache(dir.resolve("other")).stats().count shouldBe 0
        }
    }

    @Test
    fun `inspect, ls, verify and artifact sbom, provenance, list, show and cache read through the cache`() {
        MiniRegistry().use { registry ->
            val image = pushLayout(registry, writeAlpineLayout(dir.resolve("a")), "readers/app", "1")
            val repository = image.substringBeforeLast(':')
            val config = registry.putBlob("readers/files", "application/vnd.example.config+json", """{"name":"x"}""".encodeToByteArray())
            val file = registry.putBlob("readers/files", "text/plain", "a".encodeToByteArray())
            registry.putManifest(
                "readers/files",
                "v1",
                MediaTypes.OCI_MANIFEST,
                ImageManifest(MediaTypes.OCI_MANIFEST, config, listOf(file)).encode(),
            )
            val commands = listOf(
                listOf("inspect", image),
                listOf("ls", repository),
                listOf("artifact", "sbom", "--json", image),
                listOf("artifact", "provenance", image),
                listOf("artifact", "show", "${registry.authority}/readers/files:v1"),
                listOf("verify", image),
                listOf("artifact", "list", image),
                listOf("artifact", "cache", image),
            )
            for (command in commands) {
                runKirc(*command.toTypedArray(), "--insecure", "--cache-dir", cacheDir)
            }
            val cached = DiskBlobCache(Path.of(cacheDir)).stats().count
            withClue("the image config, read while resolving the platform, and the artifact's") { cached shouldBe 2 }
            val reads = registry.blobReads

            for (command in commands) {
                val run = runKirc(*command.toTypedArray(), "--insecure", "--cache-dir", cacheDir)
                withClue("${command.joinToString(" ")}: ${run.stderr}") { run.status shouldNotBe 2 }
            }
            withClue("the second round read every blob from the cache") { registry.blobReads shouldBe reads }

            for (command in commands) {
                val run = runKirc(*command.toTypedArray(), "--insecure", "--no-cache", "--cache-dir", dir.resolve("none").toString())
                withClue("${command.joinToString(" ")} takes --no-cache: ${run.stderr}") { run.status shouldNotBe 2 }
            }
            DiskBlobCache(dir.resolve("none")).stats().count shouldBe 0
        }
    }

    @Test
    fun `the cache help names the location and the limit variable`() {
        val help = runKirc("cache", "--help").out
        help shouldContain "Library/Caches/kirc"
        help shouldContain "KIRC_CACHE_MAX"
        runKirc("--help").out shouldContain "cache"
    }
}
