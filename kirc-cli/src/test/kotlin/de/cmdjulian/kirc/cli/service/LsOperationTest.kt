package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.RateLimitedException
import de.cmdjulian.kirc.cli.MockRegistry
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(60)
class LsOperationTest {
    private val amd64 = Platform("linux", "amd64")
    private val hex = "a".repeat(64)

    private fun MockRegistry.alias(repo: String, tag: String, alias: String) {
        val (mediaType, bytes) = manifest(repo, tag)!!
        putManifest(repo, mediaType, bytes, alias)
    }

    private suspend fun MockRegistry.tags(request: LsRequest.() -> LsRequest = { this }): LsResult.Tags =
        listTarget(LsRequest("$authority/app", RegistryAccess(insecure = true)).request()).shouldBeInstanceOf<LsResult.Tags>()

    @Test
    fun `attached tags are recognized and the zero time is no time`() {
        isAttachedTag("sha256-$hex").shouldBeTrue()
        isAttachedTag("sha256-$hex.sig").shouldBeTrue()
        isAttachedTag("sha256-$hex.att").shouldBeTrue()
        isAttachedTag("sha256-$hex.sbom").shouldBeTrue()
        isAttachedTag("sha256-$hex.other").shouldBeFalse()
        isAttachedTag("sha256-abc").shouldBeFalse()
        isAttachedTag("v1").shouldBeFalse()
        creationTime("0001-01-01T00:00:00Z") shouldBe ""
        creationTime(null) shouldBe ""
        creationTime("2026-12-16T00:00:00Z") shouldBe "2026-12-16T00:00:00Z"
    }

    @Test
    fun `the tags tools attach are hidden unless asked for`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", amd64)
            registry.alias("app", "v1", "sha256-$hex.sig")
            registry.alias("app", "v1", "sha256-$hex")

            val plain = registry.tags()
            plain.output.tags shouldContainExactly listOf("v1")
            plain.hiddenTags shouldBe 2
            registry.tags { copy(attachedTags = true) }.output.tags.size shouldBe 3
            registry.tags { copy(attachedTags = true) }.hiddenTags shouldBe 0
        }
    }

    @Test
    fun `a digest search checks the newest tags up to the limit and says when it stopped`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "1.0", amd64)
            registry.alias("app", "1.0", "latest")
            registry.seedImage("app", "1.1", amd64)
            registry.seedImage("app", "1.2", amd64)

            val all = registry.tags { copy(digest = digest.toString(), digestChecks = 0) }
            all.output.tags.toSet() shouldBe setOf("1.0", "latest")
            all.digestSearch.shouldNotBeNull().complete.shouldBeTrue()
            all.digestSearch.note().shouldBeNull()

            val limited = registry.tags { copy(digest = digest.toString(), digestChecks = 2, parallelism = 1) }
            val search = limited.digestSearch.shouldNotBeNull()
            search.checked shouldBe 2
            search.candidates shouldBe 4
            search.complete.shouldBeFalse()
            search.note().shouldNotBeNull() shouldContain "checked the newest 2 of 4 tags"

            shouldThrow<InvalidRequestException> { registry.tags { copy(digest = digest.toString(), digestChecks = -1) } }
        }
    }

    @Test
    fun `a tag that disappears during a digest search is skipped, a rate limit ends the listing`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "1.0", amd64)
            registry.seedImage("app", "gone", amd64)
            registry.rawJson["/v2/app/manifests/gone"] = 404 to """{"errors":[{"code":"MANIFEST_UNKNOWN","message":"gone"}]}"""

            registry.tags { copy(digest = digest.toString()) }.output.tags shouldContainExactly listOf("1.0")

            registry.rawJson["/v2/app/manifests/gone"] = 403 to """{"errors":[{"code":"DENIED","message":"no"}]}"""
            val rows = registry.tags { copy(details = true) }.rows.shouldNotBeNull()
            val denied = rows.single { it.tag == "gone" }
            denied.error.shouldNotBeNull() shouldContain "no"
            rows.single { it.tag == "1.0" }.error.shouldBeNull()

            registry.rawJson["/v2/app/manifests/gone"] = 429 to """{"errors":[{"code":"TOOMANYREQUESTS","message":"slow down"}]}"""
            shouldThrow<RateLimitedException> { registry.tags { copy(details = true) } }
            shouldThrow<RateLimitedException> { registry.tags { copy(digest = digest.toString()) } }
        }
    }
}
