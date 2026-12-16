package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.BlobCache
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
        text.out shouldContain "Path:   $cacheDir"
        text.out shouldContain "Blobs:  0"
        text.out shouldContain "Limit:  10.0 GiB"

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
            // only the configs the platform resolution reads (two for the diff, one for dive), no layer
            registry.blobReads - reads shouldBe 3

            val listed = runKirc("cache", "ls", "--cache-dir", cacheDir).out
            // b's layer joined; its config was read by the platform resolution, not through the cache
            listed shouldContain "Blobs:  4"

            runKirc("cache", "prune", "--cache-dir", cacheDir).out shouldContain "Removed 0 blobs (0 B), 4 blobs"
            val pruned = json(runKirc("cache", "prune", "--all", "--json", "--cache-dir", cacheDir).out)
            pruned["removed"]!!.jsonPrimitive.long shouldBe 4
            pruned["blobs"]!!.jsonPrimitive.long shouldBe 0
            BlobCache(Path.of(cacheDir)).stats().count shouldBe 0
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
            BlobCache(dir.resolve("other")).stats().count shouldBe 0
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
