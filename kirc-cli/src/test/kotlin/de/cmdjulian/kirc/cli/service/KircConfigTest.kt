package de.cmdjulian.kirc.cli.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class KircConfigTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `loading a missing config file returns defaults without creating anything`() {
        val path = dir.resolve("nested/config.json")

        val config = KircConfigStore.load(path)

        config shouldBe KircConfig()
        Files.exists(path).shouldBeFalse()
        Files.exists(path.parent).shouldBeFalse()
    }

    @Test
    fun `saving and loading round-trips configured values and omits unset fields`() {
        val path = dir.resolve("kirc/config.json")
        val initial = KircConfig(
            platform = "linux/amd64",
            parallelism = 6,
            insecureRegistries = listOf("localhost:5000", "registry.internal"),
            cache = KircConfig.CacheSettings(max = "20G", registryCopy = true),
        )

        KircConfigStore.save(initial, path)

        Files.exists(path).shouldBeTrue()
        val raw = Files.readString(path)
        raw shouldContain "\"platform\": \"linux/amd64\""
        raw.contains("scan").shouldBeFalse()
        KircConfigStore.load(path) shouldBe initial
    }

    @Test
    fun `init creates an empty config file and refuses to overwrite without force`() {
        val path = dir.resolve("config.json")

        KircConfigStore.init(path)
        Files.readString(path).trim() shouldBe "{}"
        shouldThrow<InvalidRequestException> { KircConfigStore.init(path) }.message shouldContain "already exists"

        KircConfigStore.save(KircConfig(parallelism = 3), path)
        KircConfigStore.init(path, force = true)
        KircConfigStore.load(path) shouldBe KircConfig()
    }

    @Test
    fun `invalid JSON or invalid values fail with InvalidRequestException`() {
        val path = dir.resolve("bad.json")
        Files.writeString(path, "{not json")
        shouldThrow<InvalidRequestException> { KircConfigStore.load(path) }.message shouldContain "invalid JSON"

        Files.writeString(path, """{"parallelism": 0}""")
        shouldThrow<InvalidRequestException> { KircConfigStore.load(path) }.message shouldContain "parallelism"

        Files.writeString(path, """{"cache": {"max": "lots"}}""")
        shouldThrow<InvalidRequestException> { KircConfigStore.load(path) }.message shouldContain "cache.max"

        Files.writeString(path, """{"scan": {"osvUrl": "ftp://invalid"}}""")
        shouldThrow<InvalidRequestException> { KircConfigStore.load(path) }.message shouldContain "scan.osvUrl"
    }

    @Test
    fun `blobCache honors enabled, max, and dir`() {
        val cacheDir = dir.resolve("blobs")
        KircConfig(cache = KircConfig.CacheSettings(enabled = false, dir = cacheDir.toString())).blobCache().shouldBeNull()
        KircConfig(cache = KircConfig.CacheSettings(dir = cacheDir.toString())).blobCache(noCache = true).shouldBeNull()

        val cache = KircConfig(cache = KircConfig.CacheSettings(dir = cacheDir.toString(), max = "500M")).blobCache().shouldNotBeNull()
        cache.root shouldBe cacheDir
        cache.maxBytes shouldBe (500L shl 20)
    }

    @Test
    fun `config keys validate inputs and unset cleans up empty sections`() {
        var cfg = KircConfig()
        cfg = KircConfigKeys.require("platform").set(cfg, "linux/arm64")
        cfg = KircConfigKeys.require("cache.max").set(cfg, "2G")
        cfg = KircConfigKeys.require("cache.enabled").set(cfg, "false")
        cfg = KircConfigKeys.require("insecureRegistries").set(cfg, "a:5000, b:5000 , a:5000")
        cfg.platform shouldBe "linux/arm64"
        cfg.cache shouldBe KircConfig.CacheSettings(enabled = false, max = "2G")
        cfg.insecureRegistries shouldBe listOf("a:5000", "b:5000")

        shouldThrow<InvalidRequestException> { KircConfigKeys.require("unknown") }
        shouldThrow<InvalidRequestException> { KircConfigKeys.require("platform").set(cfg, "linux/amd645") }
        shouldThrow<InvalidRequestException> { KircConfigKeys.require("platform").set(cfg, "linxu/amd64") }
        shouldThrow<InvalidRequestException> { KircConfigKeys.require("insecureRegistries").set(cfg, "https://localhost:5000") }
        shouldThrow<InvalidRequestException> { KircConfigKeys.require("parallelism").set(cfg, "0") }
        shouldThrow<InvalidRequestException> { KircConfigKeys.require("cache.enabled").set(cfg, "maybe") }
        shouldThrow<InvalidRequestException> { KircConfigKeys.require("cache.max").set(cfg, "nope") }

        cfg = KircConfigKeys.require("cache.max").unset(cfg)
        cfg = KircConfigKeys.require("cache.enabled").unset(cfg)
        cfg.cache.shouldBeNull()
    }

    @Test
    fun `KIRC_CONFIG supports inline JSON and file path overrides, while explicit path wins`() {
        val inline = KircConfigStore.load(env = mapOf(CONFIG_ENV to """{"platform":"linux/amd64","parallelism":3}"""))
        inline.platform shouldBe "linux/amd64"
        inline.parallelism shouldBe 3

        shouldThrow<InvalidRequestException> {
            KircConfigStore.load(env = mapOf(CONFIG_ENV to """{"platform":"linux/amd645"}"""))
        }.message shouldContain "amd645"

        val envFile = dir.resolve("env-config.json")
        KircConfigStore.save(KircConfig(parallelism = 5), envFile)
        KircConfigStore.load(env = mapOf(CONFIG_ENV to envFile.toString())).parallelism shouldBe 5

        val explicitFile = dir.resolve("explicit.json")
        KircConfigStore.save(KircConfig(parallelism = 9), explicitFile)
        KircConfigStore.load(explicitFile, env = mapOf(CONFIG_ENV to """{"parallelism":3}""")).parallelism shouldBe 9
    }
}
