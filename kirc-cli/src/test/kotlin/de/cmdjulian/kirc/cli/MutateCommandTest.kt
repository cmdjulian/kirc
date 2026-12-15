package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.cli.service.AppendedLayer
import de.cmdjulian.kirc.cli.service.prepareAppendedLayer
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.time.Duration.Companion.seconds

class MutateCommandTest {
    @Test
    fun `mutate of a multi-platform tag keeps the index and replaces only the mutated platform`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            val attestation = Descriptor(
                MediaTypes.OCI_MANIFEST,
                Digest.of("attestation".encodeToByteArray()),
                11,
                annotations = mapOf(
                    Annotations.DOCKER_REFERENCE_TYPE to Annotations.ATTESTATION_MANIFEST,
                    Annotations.DOCKER_REFERENCE_DIGEST to amd64.digest.toString(),
                ),
                platform = Platform("unknown", "unknown"),
            )
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64, attestation)).encode()
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, index)

            MutateCommand().parse(listOf("--platform", "linux/amd64", "-l", "org.example=1", "${registry.authority}/app:latest"))

            val (mediaType, bytes) = registry.manifest("app", "latest").shouldNotBeNull()
            mediaType shouldBe MediaTypes.OCI_INDEX
            val newIndex = Manifest.parse(bytes, mediaType).shouldBeInstanceOf<ImageIndex>()
            // the stale attestation of the old amd64 manifest is dropped, arm64 is untouched
            newIndex.manifests shouldHaveSize 2
            newIndex.manifests[1] shouldBe arm64
            val mutated = newIndex.manifests[0]
            mutated.platform shouldBe amd64.platform
            mutated.digest shouldNotBe amd64.digest
            val (mutatedType, mutatedBytes) = registry.manifest("app", mutated.digest.toString()).shouldNotBeNull()
            mutated.size shouldBe mutatedBytes.size.toLong()
            val manifest = Manifest.parse(mutatedBytes, mutatedType).shouldBeInstanceOf<ImageManifest>()
            val config = ImageConfig.parse(registry.blob("app", manifest.config.digest).shouldNotBeNull())
            config.config.shouldNotBeNull().labels shouldContain ("org.example" to "1")
        }
    }

    @Test
    fun `cancelling mutate while it gzips an appended layer stops it and deletes the temp layer`(@TempDir dir: Path): Unit = runBlocking {
        assumeTrue(EndlessFifo.supported, "needs mkfifo")
        MiniRegistry().use { registry ->
            val image = registry.image(Platform("linux", "amd64"))
            val (mediaType, bytes) = registry.manifest("app", image.digest.toString()).shouldNotBeNull()
            registry.putManifest("app", "latest", mediaType, bytes)
            // a plain-tar layer that never ends ("xx" for the gzip sniff), so the gzip step runs until it is cancelled
            val layer = EndlessFifo(dir.resolve("layer.tar"), "xx".encodeToByteArray())
            val tempLayers = { Files.list(tempDirectory).use { files -> files.filter(::isTempLayer).toList().toSet() } }
            val before = tempLayers()
            val failure = AtomicReference<Throwable?>()
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val job = scope.launch {
                try {
                    MutateCommand().parse(listOf("--append", layer.path.toString(), "${registry.authority}/app:latest"))
                } catch (e: Throwable) {
                    failure.set(e)
                    throw e
                }
            }
            try {
                withContext(Dispatchers.IO) { layer.awaitConsuming() }.shouldBeTrue()

                job.cancel()
                withClue("mutate did not stop on cancel") { withTimeout(20.seconds) { job.join() } }

                failure.get().shouldBeInstanceOf<CancellationException>()
                tempLayers() shouldBe before
            } finally {
                withContext(Dispatchers.IO) { layer.close() }
                job.cancelAndJoin()
                scope.cancel()
            }
        }
    }

    @Test
    fun `mutate to another registry sends --creds only to the destination registry`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry(basicAuth = "reader:READ").use { source ->
            MiniRegistry(basicAuth = "me:SECRET").use { destination ->
                source.tagImage("app", "1", Platform("linux", "amd64"))
                val authfile = dir.resolve("config.json")
                DockerConfig.of(source.authority, Credentials.basic("reader", "READ")).write(authfile)

                val result = runCatching {
                    MutateCommand().parse(
                        listOf(
                            "--creds", "me:SECRET", "--authfile", authfile.toString(), "-l", "org.example=1",
                            "${source.authority}/app:1", "-t", "${destination.authority}/app:1",
                        ),
                    )
                }

                source.authorizations shouldNotContain MiniRegistry.basic("me:SECRET")
                result.getOrThrow()
                destination.manifest("app", "1").shouldNotBeNull()
            }
        }
    }

    @Test
    fun `mutate authenticates to the source registry with --src-creds`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry(basicAuth = "reader:READ").use { source ->
            MiniRegistry(basicAuth = "me:SECRET").use { destination ->
                source.tagImage("app", "1", Platform("linux", "amd64"))
                val authfile = dir.resolve("config.json").also { Files.writeString(it, "{}") }

                MutateCommand().parse(
                    listOf(
                        "--src-creds", "reader:READ", "--dest-creds", "me:SECRET", "--authfile", authfile.toString(),
                        "-l", "org.example=1", "${source.authority}/app:1", "-t", "${destination.authority}/app:1",
                    ),
                )

                source.authorizations shouldNotContain MiniRegistry.basic("me:SECRET")
                destination.authorizations shouldNotContain MiniRegistry.basic("reader:READ")
                destination.manifest("app", "1").shouldNotBeNull()
            }
        }
    }

    @Test
    fun `attach to a multi-platform tag without --platform uses the index as subject`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val current = registry.image(Platform.current())
            val other = registry.image(Platform("linux", "s390x"))
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(current, other)).encode()
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, index)
            val sbom = Files.writeString(dir.resolve("sbom.json"), "{}")

            MutateCommand().parse(listOf("--attach", sbom.toString(), "${registry.authority}/app:latest"))

            val subject = attachedSubject(registry, Digest.of(index))
            subject.mediaType shouldBe MediaTypes.OCI_INDEX
            subject.digest shouldBe Digest.of(index)
            subject.size shouldBe index.size.toLong()
        }
    }

    @Test
    fun `attach with --platform uses the platform manifest as subject`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode()
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, index)
            val sbom = Files.writeString(dir.resolve("sbom.json"), "{}")

            MutateCommand().parse(listOf("--platform", "linux/arm64", "--attach", sbom.toString(), "${registry.authority}/app:latest"))

            val subject = attachedSubject(registry, arm64.digest)
            subject.mediaType shouldBe arm64.mediaType
            subject.digest shouldBe arm64.digest
            subject.size shouldBe arm64.size
            registry.manifest("app", "sha256-${Digest.of(index).hex}") shouldBe null
        }
    }

    @Test
    fun `attach rejects a -t destination, whose tag it would never create`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "latest", Platform("linux", "amd64"))
            val sbom = Files.writeString(dir.resolve("sbom.json"), "{}")

            val error = shouldThrow<UsageError> {
                MutateCommand().parse(
                    listOf("--attach", sbom.toString(), "${registry.authority}/app:latest", "-t", "${registry.authority}/other:x"),
                )
            }

            error.message.shouldNotBeNull() shouldContain "--tag"
            registry.manifest("other", "x") shouldBe null
        }
    }

    @Test
    fun `attach prints the subject as a reference`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val image = registry.image(Platform("linux", "amd64"))
            val (mediaType, bytes) = registry.manifest("app", image.digest.toString()).shouldNotBeNull()
            registry.putManifest("app", "latest", mediaType, bytes)
            val sbom = Files.writeString(dir.resolve("sbom.json"), "{}")

            val output = captureStdout {
                MutateCommand().parse(listOf("--attach", sbom.toString(), "${registry.authority}/app:latest"))
            }

            output shouldEndWith " -> ${registry.authority}/app@${image.digest}"
            output shouldNotContain "Descriptor("
        }
    }

    @Test
    fun `a second --platform is rejected naming mutate, whose help offers one platform`(): Unit = runBlocking {
        val error = shouldThrow<UsageError> {
            MutateCommand().parse(listOf("--platform", "linux/amd64", "--platform", "linux/arm64", "-l", "a=b", "localhost:5000/app:1"))
        }

        error.message.shouldNotBeNull() shouldContain "mutate accepts at most one --platform"
        val help = shouldThrow<PrintHelpMessage> { MutateCommand().parse(listOf("--help")) }
            .context.shouldNotBeNull().command.getFormattedHelp().orEmpty().replace(Regex("\\s+"), " ")
        help shouldNotContain "select multiple"
        help shouldContain "with --attach: the image or index IMAGE points to"
    }

    @Test
    fun `a cancel that lands as the appended layer is ready deletes the temp layer`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val image = registry.image(Platform("linux", "amd64"))
            val (mediaType, bytes) = registry.manifest("app", image.digest.toString()).shouldNotBeNull()
            registry.putManifest("app", "latest", mediaType, bytes)
            val layer = Files.createTempFile("mutate-layer-", ".tar")
            try {
                Files.writeString(layer, "plain tar layer")
                val prepared = AtomicReference<AppendedLayer>()
                val job = AtomicReference<Job>()
                // the cancel arrives after the gzip is done, before the command takes the result
                val preparer = { path: Path -> prepareAppendedLayer(path).also { prepared.set(it) }.also { job.get().cancel() } }
                val failure = AtomicReference<Throwable?>()
                val scope = CoroutineScope(Job() + Dispatchers.Default)
                job.set(
                    scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            MutateCommand(layerPreparer = preparer).parse(
                                listOf("--append", layer.toString(), "${registry.authority}/app:latest"),
                            )
                        } catch (e: Throwable) {
                            failure.set(e)
                            throw e
                        }
                    },
                )
                job.get().start()
                withTimeout(20.seconds) { job.get().join() }
                scope.cancel()

                failure.get().shouldBeInstanceOf<CancellationException>()
                val blob = prepared.get().shouldNotBeNull().blob
                withClue("temp layer $blob left behind") { Files.exists(blob).shouldBeFalse() }
            } finally {
                Files.deleteIfExists(layer)
            }
        }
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

    /** The subject of the single artifact in the referrers fallback tag of [subject]. */
    private fun attachedSubject(registry: MiniRegistry, subject: Digest): Descriptor {
        val (fallbackType, fallbackBytes) = registry.manifest("app", "sha256-${subject.hex}").shouldNotBeNull()
        val referrers = Manifest.parse(fallbackBytes, fallbackType).shouldBeInstanceOf<ImageIndex>().manifests
        referrers shouldHaveSize 1
        val (type, bytes) = registry.manifest("app", referrers.single().digest.toString()).shouldNotBeNull()
        return Manifest.parse(bytes, type).shouldBeInstanceOf<ImageManifest>().subject.shouldNotBeNull()
    }

    @Test
    fun `prepareAppendedLayer gzips a plain tar and digests the uncompressed content`(@TempDir dir: Path) {
        val content = "plain layer content".repeat(1000).encodeToByteArray()
        val layer = Files.write(dir.resolve("layer.tar"), content)

        val prepared = prepareAppendedLayer(layer)
        try {
            prepared.diffId shouldBe Digest.of(content)
            prepared.temporary.shouldBeTrue()
            GZIPInputStream(Files.newInputStream(prepared.blob)).use { it.readAllBytes() } shouldBe content
        } finally {
            Files.deleteIfExists(prepared.blob)
        }
        Files.exists(layer).shouldBeTrue()
    }

    @Test
    fun `prepareAppendedLayer streams a gzip layer larger than 2 GiB uncompressed`(@TempDir dir: Path) {
        // 33 concatenated gzip members of 64 MiB zeros each: a few MiB on disk but 2.06 GiB uncompressed,
        // more than a single byte array can hold.
        val chunk = ByteArray(64 * 1024 * 1024)
        val members = 33
        val member = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(chunk) } }.toByteArray()
        val layer = dir.resolve("big.tar.gz")
        Files.newOutputStream(layer).use { out -> repeat(members) { out.write(member) } }
        val sha = MessageDigest.getInstance("SHA-256")
        repeat(members) { sha.update(chunk) }
        val expected = Digest.parse("sha256:" + sha.digest().toHexString())

        val prepared = prepareAppendedLayer(layer)

        prepared.diffId shouldBe expected
        prepared.blob shouldBe layer
        prepared.temporary.shouldBeFalse()
    }
}

private val tempDirectory: Path = Path.of(System.getProperty("java.io.tmpdir"))

private fun isTempLayer(file: Path): Boolean = file.fileName.toString().let { it.startsWith("kirc-layer-") && it.endsWith(".tar.gz") }
