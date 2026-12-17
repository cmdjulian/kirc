package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** `kirc system config` subcommands and end-to-end configuration wiring. */
@Timeout(120)
class ConfigCommandTest {
    @TempDir
    lateinit var dir: Path

    private val configFile: Path get() = dir.resolve("kirc/config.json")

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `show does not create config file and reports defaults`() {
        val show = runKircWithConfig(configFile, "system", "config", "show")
        show.status shouldBe 0
        show.out shouldContain "not created yet"
        show.out shouldContain "platform"
        show.out shouldContain "cache.max"
        Files.exists(configFile).shouldBeFalse()

        val asJson = json(runKircWithConfig(configFile, "system", "config", "show", "--json").out)
        asJson["exists"]!!.jsonPrimitive.boolean shouldBe false
        asJson["entries"]!!.jsonArray.isEmpty().shouldBeFalse()
        Files.exists(configFile).shouldBeFalse()
    }

    @Test
    fun `set, get, show, unset, and init manage config json and mask secrets`() {
        runKircWithConfig(configFile, "system", "config", "init").status shouldBe 0
        Files.exists(configFile).shouldBeTrue()
        runKircWithConfig(configFile, "system", "config", "init").status shouldBe 2

        val setPlatform = runKircWithConfig(configFile, "system", "config", "set", "platform", "linux/amd64")
        setPlatform.status shouldBe 0
        setPlatform.out shouldContain "linux/amd64"

        val setSecret = runKircWithConfig(configFile, "system", "config", "set", "scan.nvdApiKey", "my-secret-1234")
        setSecret.status shouldBe 0
        setSecret.out shouldNotContain "my-secret-1234"
        setSecret.out shouldContain "****1234"

        val get = runKircWithConfig(configFile, "system", "config", "get", "platform")
        get.status shouldBe 0
        get.out.trim() shouldBe "linux/amd64"

        val show = runKircWithConfig(configFile, "system", "config", "show")
        show.status shouldBe 0
        show.out shouldContain "present"
        show.out shouldContain "****1234"
        show.out shouldNotContain "my-secret-1234"

        runKircWithConfig(configFile, "system", "config", "unset", "platform").status shouldBe 0
        runKircWithConfig(configFile, "system", "config", "get", "platform").out.trim() shouldBe "current platform"

        runKircWithConfig(configFile, "system", "config", "set", "platform", "linux/amd645").status shouldBe 2
        runKircWithConfig(configFile, "system", "config", "set", "parallelism", "0").status shouldBe 2
        runKircWithConfig(configFile, "system", "config", "get", "no.such.key").status shouldBe 2
    }

    @Test
    fun `configured platform and insecureRegistries apply to commands without flags`() {
        MockRegistry().use { registry ->
            val amd64 = Platform("linux", "amd64")
            val arm64 = Platform("linux", "arm64")
            registry.seedIndex("cfg/app", "1", listOf(amd64, arm64))
            val ref = "${registry.authority}/cfg/app:1"
            val cacheDir = dir.resolve("cache")

            runKircWithConfig(configFile, "system", "config", "set", "cache.dir", cacheDir.toString()).status shouldBe 0
            runKircWithConfig(configFile, "system", "config", "set", "platform", "linux/amd64").status shouldBe 0
            runKircWithConfig(configFile, "system", "config", "set", "insecureRegistries", registry.authority)
                .status shouldBe 0

            val inspectedAmd64 = json(runKircWithConfig(configFile, "inspect", "--json", ref).out)
            inspectedAmd64["Architecture"]!!.jsonPrimitive.content shouldBe "amd64"

            // Explicit --platform still overrides config.platform
            val inspectedArm64 =
                json(runKircWithConfig(configFile, "inspect", "--json", "--platform", "linux/arm64", ref).out)
            inspectedArm64["Architecture"]!!.jsonPrimitive.content shouldBe "arm64"
        }
    }
}
