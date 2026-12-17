package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.TITLE_ANNOTATION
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
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path

class ArtifactWriteTest {
    @TempDir
    lateinit var dir: Path

    private fun file(name: String, text: String): Path = Files.writeString(dir.resolve(name), text)

    private fun ok(vararg args: String): CommandRun = runKirc(*args).also { run -> withClue(run.stderr) { run.status shouldBe 0 } }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    /** The one referrer of [subject] in the referrers tag of repository `app`, and its subject. */
    private fun referrerOf(registry: MiniRegistry, subject: Digest): Pair<Descriptor, Descriptor> {
        val (type, bytes) = registry.manifest("app", "sha256-${subject.hex}").shouldNotBeNull()
        val referrers = Manifest.parse(bytes, type).shouldBeInstanceOf<ImageIndex>().manifests
        referrers shouldHaveSize 1
        val (manifestType, manifestBytes) = registry.manifest("app", referrers.single().digest.toString()).shouldNotBeNull()
        return referrers.single() to
            Manifest.parse(manifestBytes, manifestType).shouldBeInstanceOf<ImageManifest>().subject.shouldNotBeNull()
    }

    @Test
    fun `push --subject on a multi-platform tag refers to the index, list finds it and rm removes it with the referrers tag`() {
        MiniRegistry().use { registry ->
            val index =
                ImageIndex(MediaTypes.OCI_INDEX, listOf(registry.image(Platform.current()), registry.image(Platform("linux", "s390x"))))
                    .encode()
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, index)
            val host = registry.authority
            val sbom = file("sbom.spdx.json", """{"spdxVersion":"SPDX-2.3","packages":[]}""")

            val pushed = ok("artifact", "push", "--insecure", "--subject", "$host/app:latest", "$host/app", "$sbom:application/spdx+json")
            pushed.out.trim() shouldEndWith " -> ${Digest.of(index)}"
            val (entry, subject) = referrerOf(registry, Digest.of(index))
            subject.mediaType shouldBe MediaTypes.OCI_INDEX
            subject.size shouldBe index.size.toLong()
            entry.artifactType shouldBe "application/vnd.oci.artifact.v1"

            val show = json(ok("artifact", "show", "--insecure", "--json", "$host/app@${entry.digest}").out)
            show.getValue("files").jsonArray.single().jsonObject.str("title") shouldBe "sbom.spdx.json"
            show.getValue("files").jsonArray.single().jsonObject.str("mediaType") shouldBe "application/spdx+json"

            val dry = json(ok("artifact", "rm", "--insecure", "--json", "--dry-run", "$host/app@${entry.digest}").out)
            dry.str("deleted") shouldBe "false"
            registry.manifest("app", entry.digest.toString()).shouldNotBeNull()

            val removed = json(ok("artifact", "rm", "--insecure", "--json", "$host/app@${entry.digest}").out)
            removed.str("deleted") shouldBe "true"
            removed.str("referrersTag") shouldBe "$host/app:sha256-${Digest.of(index).hex}"
            registry.manifest("app", entry.digest.toString()).shouldBeNull()
            registry.manifest("app", "sha256-${Digest.of(index).hex}").shouldBeNull()
        }
    }

    @Test
    fun `push --subject --platform refers to the platform manifest, rm keeps the other referrers`() {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode())
            val host = registry.authority

            val a = file("a", "a").toString()
            ok("artifact", "push", "--insecure", "--platform", "linux/arm64", "--subject", "$host/app:latest", "$host/app", a)
            val (first, subject) = referrerOf(registry, arm64.digest)
            subject.digest shouldBe arm64.digest
            subject.mediaType shouldBe arm64.mediaType

            val second = json(
                ok(
                    "artifact", "push", "--insecure", "--json", "--artifact-type", "application/x-b",
                    "--subject", "$host/app@${arm64.digest}", "$host/app", file("b", "b").toString(),
                ).out,
            )
            ok("artifact", "rm", "--insecure", "$host/app@${first.digest}")
            val (type, bytes) = registry.manifest("app", "sha256-${arm64.digest.hex}").shouldNotBeNull()
            Manifest.parse(bytes, type).shouldBeInstanceOf<ImageIndex>().manifests.map { it.digest.toString() } shouldContainExactly
                listOf(second.str("digest"))
        }
    }

    @Test
    fun `push a tagged artifact with types, config and annotations, then pull it to a directory and as a tar`() {
        MiniRegistry().use { registry ->
            val host = registry.authority
            val values = file("values.yaml", "replicas: 2\n")
            val readme = file("README.md", "# demo\n")
            val config = file("config.json", """{"name":"demo","version":"1.0.0"}""")
            val pushed = json(
                ok(
                    "artifact", "push", "--insecure", "--json", "--artifact-type", "application/vnd.example.bundle",
                    "--config", "$config:application/vnd.example.config.v1+json", "--annotation", "org.opencontainers.image.version=1.0.0",
                    "$host/bundles:1.0", "$values:application/yaml", "$readme",
                ).out,
            )
            pushed.str("reference") shouldBe "$host/bundles:1.0"
            pushed.getValue("files").jsonArray.map { it.jsonObject.str("mediaType") } shouldBe
                listOf("application/yaml", "application/octet-stream")

            val show = json(ok("artifact", "show", "--insecure", "--json", "$host/bundles:1.0").out)
            show.str("artifactType") shouldBe "application/vnd.example.bundle"
            show.getValue("config").jsonObject.str("version") shouldBe "1.0.0"
            show.getValue("annotations").jsonObject.str("org.opencontainers.image.version") shouldBe "1.0.0"

            val out = dir.resolve("out")
            val pulled = ok("artifact", "pull", "--insecure", "$host/bundles:1.0", "$out")
            pulled.out shouldContain "values.yaml"
            Files.readString(out.resolve("values.yaml")) shouldBe "replicas: 2\n"
            Files.readString(out.resolve("README.md")) shouldBe "# demo\n"

            val again = runKirc("artifact", "pull", "--insecure", "$host/bundles:1.0", "$out")
            again.status shouldBe 2
            again.stderr shouldContain "--overwrite"
            Files.writeString(out.resolve("README.md"), "changed")
            json(ok("artifact", "pull", "--insecure", "--json", "--overwrite", "$host/bundles:1.0", "$out").out)
                .getValue("files").jsonArray shouldHaveSize 2
            Files.readString(out.resolve("README.md")) shouldBe "# demo\n"

            val tar = pullTar("$host/bundles:1.0")
            tar shouldBe mapOf("values.yaml" to "replicas: 2\n", "README.md" to "# demo\n")
        }
    }

    private fun pullTar(reference: String): Map<String, String> {
        val run = ok("artifact", "pull", "--insecure", reference, "-")
        val entries = LinkedHashMap<String, String>()
        TarArchiveInputStream(ByteArrayInputStream(run.out.encodeToByteArray())).use { tar ->
            generateSequence { tar.nextEntry }.forEach { entries[it.name] = tar.readAllBytes().decodeToString() }
        }
        return entries
    }

    @Test
    fun `push validates its arguments before it talks to the registry`() {
        val one = file("one.txt", "1").toString()
        val other = Files.createDirectories(dir.resolve("other")).resolve("one.txt").also { Files.writeString(it, "2") }.toString()
        val cases = mapOf(
            listOf("localhost:1/app", one) to "has no tag",
            listOf("--subject", "localhost:1/other:1", "localhost:1/app", one) to "repository of the artifact",
            listOf("localhost:1/app@sha256:${"a".repeat(64)}", one) to "not a digest",
            listOf("localhost:1/app:1", one, other) to "two files are named one.txt",
            listOf("--platform", "linux/amd64", "localhost:1/app:1", one) to "give --subject",
            listOf("localhost:1/app:1", dir.resolve("missing").toString()) to "file not found",
        )
        for ((args, message) in cases) {
            val run = runKirc("artifact", "push", *args.toTypedArray())
            withClue(args) {
                run.status shouldBe 2
                run.stderr shouldContain message
            }
        }
        val dry = json(ok("artifact", "push", "--dry-run", "--json", "localhost:1/app:1", one).out)
        dry.str("dryRun") shouldBe "true"
        dry.getValue("files").jsonArray.single().jsonObject.str("title") shouldBe "one.txt"
        ok("artifact", "push", "--dry-run", "localhost:1/app:1", one).out shouldContain "DRY-RUN: would push one.txt"
    }

    @Test
    fun `rm refuses images, BuildKit attestations and local layouts`() {
        MiniRegistry().use { registry ->
            val host = registry.authority
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            val image = runKirc("artifact", "rm", "--insecure", "$host/app:1")
            image.status shouldBe 1
            image.stderr shouldContain "is an image, not an artifact"
            image.stderr shouldContain "hint: kirc delete $host/app:1"

            // an image may name its config media type as its artifact type (cgr.dev does): still an image
            val (_, plainBytes) = registry.manifest("app", "1").shouldNotBeNull()
            val typed = ImageManifest.parse(plainBytes).copy(artifactType = MediaTypes.OCI_CONFIG).encode()
            registry.putManifest("app", "typed", MediaTypes.OCI_MANIFEST, typed)
            runKirc("artifact", "rm", "--insecure", "$host/app:typed").status shouldBe 1
            registry.manifest("app", "typed").shouldNotBeNull()

            val statement =
                registry.putBlob(
                    "app",
                    "application/vnd.in-toto+json",
                    "{}".encodeToByteArray(),
                    mapOf(PREDICATE to "https://spdx.dev/Document"),
                )
            val empty = registry.putBlob("app", MediaTypes.OCI_CONFIG, "{}".encodeToByteArray())
            val attestation = ImageManifest(MediaTypes.OCI_MANIFEST, empty, listOf(statement)).encode()
            registry.putManifest("app", Digest.of(attestation).toString(), MediaTypes.OCI_MANIFEST, attestation)
            val buildKit = runKirc("artifact", "rm", "--insecure", "$host/app@${Digest.of(attestation)}")
            buildKit.status shouldBe 1
            buildKit.stderr shouldContain "hint: kirc mutate --strip-attestations"
            registry.manifest("app", Digest.of(attestation).toString()).shouldNotBeNull()
        }
        runKirc("artifact", "rm", "oci:$dir").status shouldBe 2
    }

    @Test
    fun `pull refuses titles that leave the destination, name it or carry control characters`() {
        MiniRegistry().use { registry ->
            val out = Files.createDirectories(dir.resolve("out"))
            for ((i, title) in listOf("../escape.txt", ".", "a/..", "x\u001b[31m").withIndex()) {
                val blob = registry.putBlob("evil", "text/plain", "x$i".encodeToByteArray(), mapOf(TITLE_ANNOTATION to title))
                val manifest = ImageManifest(
                    mediaType = MediaTypes.OCI_MANIFEST,
                    artifactType = "application/x-evil",
                    config = registry.putBlob("evil", MediaTypes.OCI_EMPTY, "{}".encodeToByteArray()),
                    layers = listOf(blob),
                ).encode()
                registry.putManifest("evil", "$i", MediaTypes.OCI_MANIFEST, manifest)
                val run = runKirc("artifact", "pull", "--insecure", "--overwrite", "${registry.authority}/evil:$i", "$out")
                withClue(title) {
                    run.status shouldBe 1
                    run.stderr shouldContain "outside the destination"
                }
            }
            Files.exists(dir.resolve("escape.txt")) shouldBe false
            Files.isDirectory(out) shouldBe true
        }
    }

    @Test
    fun `a pushed artifact with a config but no artifact type is listed in the referrers tag under the config type`() {
        MiniRegistry().use { registry ->
            val host = registry.authority
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            val config = file("cfg.json", "{}")
            val pushed = file("f", "f").toString()
            val type = "application/vnd.example.config+json"
            ok("artifact", "push", "--insecure", "--config", "$config:$type", "--subject", "$host/app:1", "$host/app", pushed)
            val image = registry.manifest("app", "1").shouldNotBeNull().second
            val (entry, _) = referrerOf(registry, Digest.of(image))
            entry.artifactType shouldBe "application/vnd.example.config+json"
        }
    }

    private companion object {
        const val PREDICATE = "in-toto.io/predicate-type"
    }
}
