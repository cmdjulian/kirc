package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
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

class MutateRemovalTest {
    private fun ok(vararg args: String): CommandRun = runKirc(*args).also { run -> withClue(run.stderr) { run.status shouldBe 0 } }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun MiniRegistry.index(tag: String): ImageIndex {
        val (type, bytes) = manifest("app", tag).shouldNotBeNull()
        return Manifest.parse(bytes, type).shouldBeInstanceOf<ImageIndex>()
    }

    private fun MiniRegistry.imageManifest(reference: String): ImageManifest {
        val (type, bytes) = manifest("app", reference).shouldNotBeNull()
        return Manifest.parse(bytes, type).shouldBeInstanceOf<ImageManifest>()
    }

    /** A BuildKit attestation manifest for [subject] with one layer per predicate type, as an index entry. */
    private fun MiniRegistry.attestation(subject: Descriptor, vararg predicates: String): Descriptor {
        val config = putBlob("app", MediaTypes.OCI_CONFIG, "{}".encodeToByteArray())
        val layers =
            predicates.map { putBlob("app", "application/vnd.in-toto+json", """{"p":"$it"}""".encodeToByteArray(), mapOf(PREDICATE to it)) }
        val bytes = ImageManifest(MediaTypes.OCI_MANIFEST, config, layers).encode()
        putManifest("app", Digest.of(bytes).toString(), MediaTypes.OCI_MANIFEST, bytes)
        return Descriptor(
            MediaTypes.OCI_MANIFEST,
            Digest.of(bytes),
            bytes.size.toLong(),
            annotations = mapOf(REFERENCE_TYPE to "attestation-manifest", REFERENCE_DIGEST to subject.digest.toString()),
            platform = Platform("unknown", "unknown"),
        )
    }

    /** `app:multi`: amd64 (SBOM and provenance attested) and arm64 (SBOM attested). */
    private fun <T> registry(block: (MiniRegistry, Descriptor, Descriptor) -> T): T = MiniRegistry().use { registry ->
        val amd64 = registry.image(Platform("linux", "amd64"))
        val arm64 = registry.image(Platform("linux", "arm64"))
        val entries = listOf(amd64, arm64, registry.attestation(amd64, SPDX, SLSA), registry.attestation(arm64, SPDX))
        registry.putManifest("app", "multi", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, entries).encode())
        block(registry, amd64, arm64)
    }

    @Test
    fun `--strip-attestations=sbom keeps provenance layers and the platform images`() {
        registry { registry, amd64, arm64 ->
            val host = registry.authority
            val receipt = json(ok("mutate", "--insecure", "--json", "--strip-attestations=sbom", "$host/app:multi").out)
            receipt.getValue("strippedAttestations").jsonPrimitive.content shouldBe "2"
            val index = registry.index("multi")
            index.manifests.take(2) shouldBe listOf(amd64, arm64)
            val attestation = index.manifests.drop(2).single()
            attestation.annotations[REFERENCE_DIGEST] shouldBe amd64.digest.toString()
            registry.imageManifest(attestation.digest.toString()).layers.map { it.annotations[PREDICATE] } shouldContainExactly listOf(SLSA)
        }
    }

    @Test
    fun `--strip-attestations alone removes every attestation, the summary says how many`() {
        registry { registry, amd64, arm64 ->
            val run = ok("mutate", "--insecure", "--strip-attestations", "${registry.authority}/app:multi")
            run.out shouldContain "2 attestation manifests stripped"
            registry.index("multi").manifests shouldBe listOf(amd64, arm64)
        }
    }

    @Test
    fun `--remove-platform drops the image and its attestation, and refuses unknown or all platforms`() {
        registry { registry, amd64, _ ->
            val host = registry.authority
            expectFailure(1, "has no linux/s390x image", "mutate", "--insecure", "--remove-platform", "linux/s390x", "$host/app:multi")
            expectFailure(
                1, "without an image",
                "mutate", "--insecure", "--remove-platform", "linux/amd64", "--remove-platform", "linux/arm64", "$host/app:multi",
            )

            val receipt = json(ok("mutate", "--insecure", "--json", "--remove-platform", "linux/arm64", "$host/app:multi").out)
            receipt.getValue("removedPlatforms").jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("linux/arm64")
            val index = registry.index("multi")
            index.manifests.first() shouldBe amd64
            index.manifests.map { it.annotations[REFERENCE_DIGEST] ?: it.digest.toString() }.toSet() shouldBe setOf(amd64.digest.toString())
        }
    }

    @Test
    fun `--remove-platform compares normalized platforms`() {
        MiniRegistry().use { registry ->
            val v6 = registry.image(Platform("linux", "arm", "v6"), content = "v6")
            val v7 = registry.image(Platform("linux", "arm", "v7"), content = "v7")
            val arm64 = registry.image(Platform("linux", "arm64"))
            registry.putManifest("app", "arm", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(v6, v7, arm64)).encode())
            val host = registry.authority
            ok("mutate", "--insecure", "--remove-platform", "linux/arm", "$host/app:arm")
            registry.index("arm").manifests shouldBe listOf(v6, arm64)
            ok("mutate", "--insecure", "--remove-platform", "linux/arm64/v8", "$host/app:arm")
            registry.index("arm").manifests shouldBe listOf(v6)
        }
    }

    @Test
    fun `an image change and index removals combine on one index`() {
        registry { registry, amd64, arm64 ->
            val host = registry.authority
            ok("mutate", "--insecure", "--platform", "linux/amd64", "-l", "team=core", "--strip-attestations", "$host/app:multi")
            val index = registry.index("multi")
            index.manifests shouldHaveSize 2
            index.manifests[1] shouldBe arm64
            (index.manifests[0].digest == amd64.digest) shouldBe false
        }
    }

    @Test
    fun `--remove-label, --remove-env and --remove-annotation remove those from a single image`() {
        MiniRegistry().use { registry ->
            val host = registry.authority
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            ok("mutate", "--insecure", "-l", "a=1", "-l", "b=2", "-e", "X=1", "-e", "Y=2", "--annotation", "k=v", "$host/app:1")
            ok("mutate", "--insecure", "--remove-label", "a", "--remove-env", "X", "--remove-annotation", "k", "$host/app:1")
            val manifest = registry.imageManifest("1")
            manifest.annotations shouldNotContainKey "k"
            val config = json(registry.blob("app", manifest.config.digest).shouldNotBeNull().decodeToString()).getValue("config").jsonObject
            config.getValue("Labels").jsonObject.keys shouldBe setOf("b")
            config.getValue("Env").jsonArray.map { it.jsonPrimitive.content } shouldBe listOf("Y=2")

            expectFailure(2, "single-platform image", "mutate", "--insecure", "--strip-attestations", "$host/app:1")
            val combined = listOf("mutate", "--insecure", "-l", "c=3", "--remove-platform", "linux/amd64", "$host/app:1")
            expectFailure(2, "single-platform image", *combined.toTypedArray())
        }
    }

    @Test
    fun `removals are validated before the registry is reached`() {
        val image = "localhost:1/app:1"
        expectFailure(2, "--label and --remove-label both name a", "mutate", "-l", "a=1", "--remove-label", "a", image)
        expectFailure(2, "--env and --remove-env both name X", "mutate", "-e", "X=1", "--remove-env", "X", image)
        expectFailure(
            2,
            "--annotation and --remove-annotation both name k",
            "mutate",
            "--annotation",
            "k=v",
            "--remove-annotation",
            "k",
            image,
        )
        expectFailure(2, "all|sbom|provenance", "mutate", "--strip-attestations=signatures", image)
        expectFailure(2, "", "mutate", "--remove-platform", "not a platform", image)
        val help = runKirc("mutate", "--help").out
        help shouldContain "--strip-attestations"
        help shouldContain "--remove-platform"
    }

    private fun expectFailure(status: Int, message: String, vararg args: String) {
        val run = runKirc(*args)
        withClue(args.joinToString(" ") + "\n" + run.stderr) {
            run.status shouldBe status
            run.stderr shouldContain message
        }
    }

    private companion object {
        const val PREDICATE = "in-toto.io/predicate-type"
        const val REFERENCE_TYPE = "vnd.docker.reference.type"
        const val REFERENCE_DIGEST = "vnd.docker.reference.digest"
        const val SPDX = "https://spdx.dev/Document"
        const val SLSA = "https://slsa.dev/provenance/v0.2"
    }
}
