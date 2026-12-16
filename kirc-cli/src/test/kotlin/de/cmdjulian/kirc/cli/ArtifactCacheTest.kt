package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.BUILDKIT_CACHE_CONFIG
import de.cmdjulian.kirc.cli.service.ConfigEdit
import de.cmdjulian.kirc.cli.service.INLINE_CACHE_KEY
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.assertions.withClue
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.util.Base64

class ArtifactCacheTest {
    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private fun ok(vararg args: String): CommandRun = runKirc(*args).also { run -> withClue(run.stderr) { run.status shouldBe 0 } }

    /** A cache config of [blobs], each produced by one record created at `2026-12-0<i+1>`. */
    private fun cacheConfig(blobs: List<Digest>): String {
        val layers = blobs.joinToString(",") { """{"blob":"$it","parent":-1}""" }
        val records = blobs.indices.joinToString(",") { i ->
            """{"digest":"sha256:${"$i".repeat(64)}","results":[{"layer":$i,"createdAt":"2026-12-0${i + 1}T10:00:00.123Z"}]}"""
        }
        return """{"layers":[$layers],"records":[$records,{"digest":"sha256:${"f".repeat(64)}"}]}"""
    }

    @Test
    fun `artifact cache reads a registry cache as a manifest and as an index`() {
        MiniRegistry().use { registry ->
            val host = registry.authority
            val blobs = listOf("one", "two-two").map { registry.putBlob("app", MediaTypes.OCI_LAYER_TAR_GZIP, it.encodeToByteArray()) }
            val config = registry.putBlob("app", BUILDKIT_CACHE_CONFIG, cacheConfig(blobs.map { it.digest }).encodeToByteArray())
            registry.putManifest(
                "app",
                "cache-manifest",
                MediaTypes.OCI_MANIFEST,
                ImageManifest(MediaTypes.OCI_MANIFEST, config, blobs).encode(),
            )
            registry.putManifest("app", "cache-index", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, blobs + config).encode())

            for (tag in listOf("cache-manifest", "cache-index")) {
                val output = json(ok("artifact", "cache", "--insecure", "--json", "$host/app:$tag").out)
                withClue(tag) {
                    output.str("kind") shouldBe "registry"
                    output.str("records") shouldBe "3"
                    output.str("size") shouldBe "10"
                    val layers = output.getValue("layers").jsonArray.map { it.jsonObject }
                    layers.map { it.str("size") } shouldBe listOf("3", "7")
                    layers.map { it.str("createdAt") } shouldBe listOf("2026-12-01T10:00:00.123Z", "2026-12-02T10:00:00.123Z")
                }
            }
            val rich = ok("artifact", "cache", "--insecure", "$host/app:cache-index").out
            rich shouldContain "BuildKit registry cache"
            rich shouldContain "3 build steps"
            rich shouldContain "2026-12-02 10:00:00"

            val show = runKirc("artifact", "show", "--insecure", "$host/app:cache-index")
            show.status shouldBe 1
            show.stderr shouldContain "hint: kirc artifact cache"
        }
    }

    @Test
    fun `artifact cache reads the inline cache of an image and mutate --strip-inline-cache removes only it`() {
        MiniRegistry().use { registry ->
            val host = registry.authority
            val layer = registry.putBlob("app", MediaTypes.OCI_LAYER_TAR_GZIP, "layer".encodeToByteArray())
            val missing = Digest.of("gone".encodeToByteArray())
            val inline = Base64.getEncoder().encodeToString(cacheConfig(listOf(layer.digest, missing)).encodeToByteArray())
            val config = """{"architecture":"amd64","os":"linux","config":{"Env":["A=1"],"Healthcheck":{"Test":["NONE"]}},""" +
                """"rootfs":{"type":"layers","diff_ids":["$missing"]},"moby.buildkit.buildinfo.v1":"e30=","$INLINE_CACHE_KEY":"$inline"}"""
            val configBlob = registry.putBlob("app", MediaTypes.OCI_CONFIG, config.encodeToByteArray())
            registry.putManifest(
                "app",
                "1",
                MediaTypes.OCI_MANIFEST,
                ImageManifest(MediaTypes.OCI_MANIFEST, configBlob, listOf(layer)).encode(),
            )

            val output = json(ok("artifact", "cache", "--insecure", "--json", "$host/app:1").out)
            output.str("kind") shouldBe "inline"
            output.str("configBytes") shouldBe inline.length.toString()
            output.getValue("layers").jsonArray.map { it.jsonObject.str("inImage") } shouldBe listOf("true", "false")
            val rich = ok("artifact", "cache", "--insecure", "$host/app:1").out
            rich shouldContain "not in image"
            rich shouldContain "kirc mutate --strip-inline-cache"

            ok("mutate", "--insecure", "--strip-inline-cache", "-e", "B=2", "$host/app:1")
            val (type, bytes) = registry.manifest("app", "1").shouldNotBeNull()
            val manifest = Manifest.parse(bytes, type).shouldBeInstanceOf<ImageManifest>()
            val newConfig = json(registry.blob("app", manifest.config.digest).shouldNotBeNull().decodeToString())
            newConfig shouldNotContainKey INLINE_CACHE_KEY
            newConfig shouldContainKey "moby.buildkit.buildinfo.v1"
            newConfig.getValue("config").jsonObject shouldContainKey "Healthcheck"
            newConfig.getValue("config").jsonObject.getValue("Env").jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("A=1", "B=2")

            val none = runKirc("artifact", "cache", "--insecure", "$host/app:1")
            none.status shouldBe 1
            none.stderr shouldContain "has no BuildKit inline cache"
        }
    }

    @Test
    fun `ConfigEdit keeps unknown fields and matches keys like Go, ignoring case`() {
        val config = """{"os":"linux","rootfS":{"type":"layers","diff_ids":[]},"config":{"labels":{"a":"1"}},"x-vendor":{"k":1}}"""
        val digest = Digest.of("x".encodeToByteArray())
        val edited = json(ConfigEdit(labels = mapOf("a" to "1", "b" to "2"), diffIds = listOf(digest)).apply(config).decodeToString())
        edited.keys shouldBe setOf("os", "rootfS", "config", "x-vendor")
        edited.getValue("config").jsonObject.getValue("labels").jsonObject.keys shouldBe setOf("a", "b")
        edited.getValue("rootfS").jsonObject.getValue("diff_ids").jsonArray.single().jsonPrimitive.content shouldBe digest.toString()

        val untouched = """{"os":"linux"}"""
        ConfigEdit().apply(untouched).decodeToString() shouldBe untouched
        json(ConfigEdit(cmd = listOf("sh")).apply(untouched).decodeToString()).getValue("config").jsonObject.keys shouldBe setOf("Cmd")
        runCatching { ConfigEdit().apply("[]") }.exceptionOrNull().shouldNotBeNull().message shouldContain "not a JSON object"
    }
}
