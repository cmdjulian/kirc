package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class CommandBehaviourTest {
    @Test
    fun `tag of a digest reference names the new tag and its digest once`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val source = "${registry.authority}/app@$digest"

            val text = captureStdout { TagCommand().parse(listOf("--insecure", source, "v2")) }
            text shouldBe "${registry.authority}/app:v2@$digest"

            val json = captureStdout { TagCommand().parse(listOf("--json", "--insecure", source, "v3")) }
            val receipt = CliJson.decodeFromString(TagOutput.serializer(), json)
            receipt.destination shouldBe "${registry.authority}/app:v3"
            receipt.digest shouldBe digest.toString()

            val dryRun = captureStdout { TagCommand().parse(listOf("--dry-run", "--json", "${registry.authority}/app:v1@$digest", "v4")) }
            CliJson.decodeFromString(TagOutput.serializer(), dryRun).destination shouldBe "${registry.authority}/app:v4"
        }
    }

    @Test
    fun `list-tags after global options reports errors as JSON like it prints its output`(): Unit = runBlocking {
        isJsonRequested(arrayOf("-q", "list-tags", "ghcr.io/org/app"), GlobalCliConfig()).shouldBeTrue()
        isJsonRequested(arrayOf("--debug", "--no-input", "list-tags", "ghcr.io/org/app"), GlobalCliConfig()).shouldBeTrue()
        // a value named like the alias is no alias
        isJsonRequested(arrayOf("inspect", "list-tags"), GlobalCliConfig()).shouldBeFalse()

        val errBuf = ByteArrayOutputStream()
        val code = runCli(arrayOf("--no-input", "list-tags", "Invalid//Repo"), PrintStream(errBuf, true, StandardCharsets.UTF_8))
        code shouldBe 2
        val error = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf.toString(StandardCharsets.UTF_8).trim())
        error.error shouldBe "usage_error"
    }

    @Test
    fun `copy names the image after the tag of an oci or archive destination`(@TempDir dir: Path): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val source = "${registry.authority}/app:v1"

            val layout = dir.resolve("layout")
            copy("--src-insecure", source, "oci:$layout:app")
            refNames(layout) shouldBe listOf("app")

            val archive = dir.resolve("app.tar")
            copy("--src-insecure", source, "archive:$archive:app:1")
            SuspendingImageArchive.open(archive).use { it.repoTags() shouldBe listOf("app:1") }

            // local copies, from the layout written above
            val renamed = dir.resolve("renamed")
            copy("oci:$layout:app", "oci:$renamed:other")
            refNames(renamed) shouldBe listOf("other")

            val localArchive = dir.resolve("local.tar")
            copy("oci:$layout:app", "archive:$localArchive:local:2")
            SuspendingImageArchive.open(localArchive).use { it.repoTags() shouldBe listOf("local:2") }
        }
    }

    @Test
    fun `copy pushes the image named by the tag of an oci source`(@TempDir dir: Path): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val v2 = registry.seedImage("app", "v2", Platform("linux", "arm64"))
            val layout = dir.resolve("layout")
            copy("--src-insecure", "--all", "${registry.authority}/app:v1", "oci:$layout")
            copy("--src-insecure", "--all", "${registry.authority}/app:v2", "oci:$layout")
            refNames(layout) shouldBe listOf("v1", "v2")

            copy("--dest-insecure", "--all", "oci:$layout:v2", "${registry.authority}/pushed:latest")

            Digest.of(registry.manifest("pushed", "latest").shouldNotBeNull().second) shouldBe v2
        }
    }

    @Test
    fun `inspect --digest prints only the digest of an archive and --referrers is rejected for it`(@TempDir dir: Path): Unit = runBlocking {
        MockRegistry().use { registry ->
            val digest = registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val archive = dir.resolve("app.tar")
            copy("--src-insecure", "${registry.authority}/app:v1", archive.toString())

            captureStdout { InspectCommand().parse(listOf("--digest", archive.toString())) } shouldBe digest.toString()
            shouldThrow<UsageError> {
                InspectCommand().parse(listOf("--referrers", archive.toString()))
            }.message shouldContain "--referrers"
        }
    }

    @Test
    fun `a corrupt dir manifest is an I-O error, not a usage error`(@TempDir dir: Path): Unit = runBlocking {
        val broken = Files.createDirectories(dir.resolve("broken"))
        Files.writeString(broken.resolve("manifest.json"), """{"schemaVersion": 2, "mediaType": "application/vnd.oci""")

        val errBuf = ByteArrayOutputStream()
        val code = runCli(
            arrayOf("--json", "copy", "dir:$broken", "oci:${dir.resolve("out")}"),
            PrintStream(errBuf, true, StandardCharsets.UTF_8),
        )

        val error = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf.toString(StandardCharsets.UTF_8).trim())
        error.error shouldBe "io_error"
        error.message shouldContain "manifest.json"
        code shouldBe 1
    }

    @Test
    fun `update reports a non-JSON release response as an execution error`(@TempDir dir: Path): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val body = "<html>captive portal</html>".encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val command = UpdateCommand(
                githubApiBase = "http://127.0.0.1:${server.address.port}",
                currentVersionProvider = { "2.0.0" },
                targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = dir.resolve("kirc.jar")) },
            )
            shouldThrow<CliExecutionError> { command.parse(listOf("--check")) }.message shouldContain "unexpected response"
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `sync --dry-run reports the destinations a real sync writes`(@TempDir dir: Path): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val source = "${registry.authority}/app"
            val mirror = dir.resolve("mirror")

            fun sync(vararg args: String): SyncOutput = runBlocking {
                CliJson.decodeFromString(
                    SyncOutput.serializer(),
                    captureStdout { SyncCommand().parse(listOf("--json", "--src-insecure", "--dest-insecure", *args)) },
                )
            }

            val dryOci = sync("--dry-run", "--dest", "oci", source, mirror.toString()).tags.single()
            val realOci = sync("--dest", "oci", source, mirror.toString()).tags.single()
            dryOci.destination shouldBe mirror.resolve("v1").toString()
            dryOci.destination shouldBe realOci.destination

            val dryDocker = sync("--dry-run", source, "docker://${registry.authority}/mirror").tags.single()
            val realDocker = sync(source, "docker://${registry.authority}/mirror").tags.single()
            dryDocker.destination shouldBe "${registry.authority}/mirror:v1"
            dryDocker.destination shouldBe realDocker.destination
        }
    }

    @Test
    fun `sync to an oci-prefixed destination writes into that directory, with or without --dest oci`(@TempDir dir: Path): Unit =
        runBlocking {
            MockRegistry().use { registry ->
                registry.seedImage("app", "v1", Platform("linux", "amd64"))
                val source = "${registry.authority}/app"

                fun sync(vararg args: String): SyncOutput = runBlocking {
                    CliJson.decodeFromString(
                        SyncOutput.serializer(),
                        captureStdout { SyncCommand().parse(listOf("--json", "--src-insecure", *args)) },
                    )
                }

                val explicit = dir.resolve("explicit")
                sync("--dest", "oci", source, "oci:$explicit").tags.single().destination shouldBe explicit.resolve("v1").toString()
                Files.isRegularFile(explicit.resolve("v1").resolve("oci-layout")).shouldBeTrue()

                val implied = dir.resolve("implied")
                sync("--dry-run", source, "oci:$implied").tags.single().destination shouldBe implied.resolve("v1").toString()
                sync(source, "oci:$implied").tags.single().destination shouldBe implied.resolve("v1").toString()
                Files.isRegularFile(implied.resolve("v1").resolve("oci-layout")).shouldBeTrue()

                shouldThrow<UsageError> {
                    SyncCommand().parse(listOf("--src-insecure", "--dest", "docker", source, "oci:$implied"))
                }.message shouldContain "oci:"
            }
        }

    @Test
    fun `sync help offers only the source it supports, a repository on a registry`(): Unit = runBlocking {
        val help = helpOf(SyncCommand())

        help shouldContain "Source repository"
        help shouldNotContain "repository or reference"
        help shouldNotContain "Source transport (docker, oci)"
        shouldThrow<UsageError> { SyncCommand().parse(listOf("--src", "oci", "reg.example/app", "oci:/tmp/mirror")) }
    }

    @Test
    fun `copy help says --dest-compress gzips the whole destination archive`(): Unit = runBlocking {
        val help = helpOf(CopyCommand())

        help shouldNotContain "archive layers"
        help shouldContain "--dest-compress Compress the destination archive with gzip"
    }

    @Test
    fun `mutate --attach combined with an image mutation is a usage error`(@TempDir dir: Path): Unit = runBlocking {
        val sbom = dir.resolve("sbom.json").also { Files.writeString(it, "{}") }
        val layer = dir.resolve("layer.tar").also { Files.writeString(it, "") }
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val image = "${registry.authority}/app:v1"
            for (mutation in listOf(
                listOf("--label", "team=core"),
                listOf("-e", "A=1"),
                listOf("--cmd", "sh"),
                listOf("--append", "$layer"),
            )) {
                shouldThrow<UsageError> {
                    MutateCommand().parse(mutation + listOf("--insecure", "--attach", "$sbom", image))
                }.message shouldContain "--attach"
                shouldThrow<UsageError> {
                    MutateCommand().parse(mutation + listOf("--dry-run", "--attach", "$sbom", image))
                }.message shouldContain "--attach"
            }
        }
    }

    @Test
    fun `inspect --json, --config and --referrers on an artifact manifest digest print their output, not the table`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val subject = registry.seedImage("app", "v1", Platform("linux", "amd64"))
            val config = "{}".encodeToByteArray()
            val sbom = """{"spdxVersion":"SPDX-2.3"}""".encodeToByteArray()
            val artifact = ImageManifest(
                mediaType = MediaTypes.OCI_MANIFEST,
                artifactType = "application/spdx+json",
                config = Descriptor(MediaTypes.OCI_EMPTY, registry.putBlob("app", config), config.size.toLong()),
                layers = listOf(Descriptor("application/spdx+json", registry.putBlob("app", sbom), sbom.size.toLong())),
            ).encode()
            val digest = registry.putManifest("app", MediaTypes.OCI_MANIFEST, artifact)
            val image = "${registry.authority}/app@$digest"

            val json = captureStdout { InspectCommand().parse(listOf("--json", "--insecure", image)) }
            val output = CliJson.decodeFromString(InspectOutput.serializer(), json)
            output.digest shouldBe digest.toString()
            output.layers shouldBe listOf(Digest.of(sbom).toString())

            captureStdout { InspectCommand().parse(listOf("--config", "--insecure", image)) } shouldBe "{}"

            val referrers = captureStdout { InspectCommand().parse(listOf("--referrers", "--insecure", image)) }
            CliJson.decodeFromString(ReferrersOutput.serializer(), referrers).subject shouldBe digest.toString()
            subject shouldNotBe digest
        }
    }

    @Test
    fun `mutate of a digest reference pushes by the new digest, or to the tag it names`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val old = registry.seedImage("app", "v1", Platform("linux", "amd64"))

            val byDigest = captureStdout {
                MutateCommand().parse(listOf("--json", "--insecure", "-l", "team=a", "${registry.authority}/app@$old"))
            }
            val receipt = CliJson.decodeFromString(MutateOutput.serializer(), byDigest)
            val newDigest = receipt.digest.shouldNotBeNull()
            newDigest shouldNotBe old.toString()
            receipt.destination shouldBe "${registry.authority}/app@$newDigest"
            registry.manifest("app", newDigest).shouldNotBeNull()
            Digest.of(registry.manifest("app", "v1").shouldNotBeNull().second) shouldBe old

            val text = captureStdout {
                MutateCommand().parse(listOf("--insecure", "-l", "team=b", "${registry.authority}/app:v1@$old"))
            }
            val tagged = Digest.of(registry.manifest("app", "v1").shouldNotBeNull().second)
            tagged shouldNotBe old
            text shouldBe "${registry.authority}/app:v1@$tagged"
        }
    }

    @Test
    fun `mutate of a multi-platform digest pushes the new index by its own digest`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val amd64 = registry.seedImage("app", "amd64", Platform("linux", "amd64"))
            val (_, amd64Bytes) = registry.manifest("app", "amd64").shouldNotBeNull()
            val entry = Descriptor(MediaTypes.OCI_MANIFEST, amd64, amd64Bytes.size.toLong(), platform = Platform("linux", "amd64"))
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(entry)).encode()
            val old = registry.putManifest("app", MediaTypes.OCI_INDEX, index, tag = "latest")

            val out = captureStdout {
                MutateCommand().parse(
                    listOf("--json", "--insecure", "--platform", "linux/amd64", "-l", "team=a", "${registry.authority}/app@$old"),
                )
            }

            val receipt = CliJson.decodeFromString(MutateOutput.serializer(), out)
            val newIndex = receipt.digest.shouldNotBeNull()
            newIndex shouldNotBe old.toString()
            receipt.destination shouldBe "${registry.authority}/app@$newIndex"
            registry.manifest("app", newIndex).shouldNotBeNull().first shouldBe MediaTypes.OCI_INDEX
            registry.manifest("app", "latest").shouldNotBeNull().second shouldBe index
        }
    }

    private suspend fun copy(vararg args: String) {
        val _ = captureStdout { CopyCommand().parse(listOf("-q", *args)) }
    }

    private fun refNames(layout: Path): List<String?> =
        ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json"))).manifests.map { it.annotations[Annotations.REF_NAME] }

    /** The help text of [command] with its line wrapping undone. */
    private suspend fun helpOf(command: CoreSuspendingCliktCommand): String {
        val help = shouldThrow<PrintHelpMessage> { command.parse(listOf("--help")) }
        return command.getFormattedHelp(help).orEmpty().replace(Regex("\\s+"), " ")
    }

    private suspend fun captureStdout(block: suspend () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
            block()
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8).trim()
    }
}
