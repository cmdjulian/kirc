package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.cli.MockRegistry
import de.cmdjulian.kirc.cli.deleteSummary
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(60)
class DeleteOperationTest {
    private val amd64 = Platform("linux", "amd64")

    /** Tags the manifest of [repo]:[tag] also as [alias]. */
    private fun MockRegistry.alias(repo: String, tag: String, alias: String) {
        val (mediaType, bytes) = manifest(repo, tag)!!
        putManifest(repo, mediaType, bytes, alias)
    }

    private fun MockRegistry.request(ref: String, dryRun: Boolean = false, allTags: Boolean = false) =
        DeleteRequest("$authority/$ref", RegistryAccess(insecure = true), dryRun = dryRun, allTags = allTags)

    @Test
    fun `a tag delete removes only the tag where the registry can`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "latest", amd64)
            registry.alias("app", "latest", "v1")

            val dry = deleteImage(registry.request("app:latest", dryRun = true))
            dry.deleted shouldBe false
            dry.digest shouldBe digest.toString()
            dry.otherTags shouldContainExactly listOf("v1")
            deleteSummary(dry) shouldContain "v1"

            val receipt = deleteImage(registry.request("app:latest"))
            receipt.method shouldBe "tag"
            receipt.deletedTags shouldContainExactly listOf("latest")
            registry.manifest("app", "latest").shouldBeNull()
            registry.manifest("app", "v1").shouldNotBeNull()
            registry.manifest("app", digest.toString()).shouldNotBeNull()

            shouldThrow<NotFoundException> { deleteImage(registry.request("app:latest", dryRun = true)) }
        }
    }

    @Test
    fun `a registry that deletes by digest only refuses to take other tags along unless asked`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "latest", amd64)
            registry.alias("app", "latest", "v1")
            registry.tagDeleteStatus = 405

            val refused = shouldThrow<OperationFailedException> { deleteImage(registry.request("app:latest")) }
            refused.message shouldContain "deletes manifests by digest only"
            refused.message shouldContain "also tagged v1"
            refused.message shouldContain "--all-tags (MCP: allTags)"
            registry.manifest("app", digest.toString()).shouldNotBeNull()

            val receipt = deleteImage(registry.request("app:latest", allTags = true))
            receipt.method shouldBe "digest"
            receipt.deletedTags shouldContainExactly listOf("latest", "v1")
            registry.manifest("app", digest.toString()).shouldBeNull()
        }
    }

    @Test
    fun `a tag alone is deleted by digest when the registry cannot delete tags`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("solo", "1", amd64)
            registry.tagDeleteStatus = 400

            val receipt = deleteImage(registry.request("solo:1"))
            receipt.method shouldBe "digest"
            receipt.deletedTags shouldContainExactly listOf("1")
            receipt.otherTags shouldBe emptyList()
            registry.manifest("solo", digest.toString()).shouldBeNull()
        }
    }

    @Test
    fun `a dry run by digest names every tag the delete takes`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "a", amd64)
            registry.alias("app", "a", "b")
            val dry = deleteImage(registry.request("app@$digest", dryRun = true))
            dry.method shouldBe "digest"
            dry.deletedTags.toSet() shouldBe setOf("a", "b")
        }
    }
}
