package de.cmdjulian.kirc.cli

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/** The containers `smoke-test.sh` runs (privileged, on CI and developer machines) are pinned and kept up to date. */
class SmokeTestScriptTest {
    private val script: String = Files.readString(Path.of(System.getProperty("kirc.smokeScript", "smoke-test.sh")))
    private val renovate: JsonObject =
        Json.parseToJsonElement(Files.readString(Path.of(System.getProperty("kirc.renovateConfig", "../.github/renovate.json")))).jsonObject

    /** The image of each `docker run` command: its last argument. */
    private val images: List<String> = Regex("""docker run [^)\n]*""").findAll(script)
        .map { it.value.trim().split(Regex("""\s+""")).last() }
        .toList()

    @Test
    fun `every container is pinned by digest`() {
        images.shouldNotBeEmpty()
        images.forEach { it shouldMatch Regex("""[\w./-]+:[\w.-]+@sha256:[a-f0-9]{64}""") }
    }

    @Test
    fun `a Renovate regex manager updates every container`() {
        val managers = renovate["customManagers"]?.jsonArray.orEmpty().map { it.jsonObject }
            .filter { manager ->
                manager["managerFilePatterns"]?.jsonArray.orEmpty().any { pattern ->
                    Regex(pattern.jsonPrimitive.content.removeSurrounding("/")).containsMatchIn("kirc-cli/smoke-test.sh")
                }
            }
        managers.shouldNotBeEmpty()
        val matchStrings = managers.flatMap { manager -> manager["matchStrings"]!!.jsonArray.map { Regex(it.jsonPrimitive.content) } }
        images.forEach { image ->
            val match = matchStrings.firstNotNullOfOrNull { it.find(image) }
            (match?.groups?.get("currentDigest")?.value) shouldBe image.substringAfter("@")
            (match?.groups?.get("depName")?.value + ":" + match?.groups?.get("currentValue")?.value) shouldBe image.substringBefore("@")
        }
    }
}
