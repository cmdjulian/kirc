package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.cli.service.defaultPlatform
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

class CliTest {
    @Test
    fun `parseImageLocation defaults unprefixed values to registry`() {
        val loc = parseImageLocation("alpine:3.21")
        loc.shouldBeInstanceOf<ImageLocation.RegistryRefLoc>()
        loc.reference.familiarString shouldBe "alpine:3.21"
    }

    @Test
    fun `parseImageLocation treats every archive extension as a local archive, also the zstd spellings`() {
        listOf("img.tar", "img.tar.gz", "img.tgz", "img.tar.zst", "img.tar.zstd", "img.tzst", "IMG.TAR.ZSTD").forEach { name ->
            withClue(name) {
                parseImageLocation(name, isDestination = true).shouldBeInstanceOf<ImageLocation.Archive>().path shouldBe Path.of(name)
            }
        }
    }

    @Test
    fun `parseImageLocation parses explicit transports`() {
        parseImageLocation("docker://ghcr.io/org/app:v1").shouldBeInstanceOf<ImageLocation.RegistryRefLoc>()

        val oci = parseImageLocation("oci:/tmp/layout:v1").shouldBeInstanceOf<ImageLocation.OciDir>()
        oci.path shouldBe Path.of("/tmp/layout")
        oci.tag?.value shouldBe "v1"

        val dir = parseImageLocation("dir:/tmp/dir").shouldBeInstanceOf<ImageLocation.DirLoc>()
        dir.path shouldBe Path.of("/tmp/dir")

        val archive = parseImageLocation("archive:/tmp/img.tar.gz").shouldBeInstanceOf<ImageLocation.Archive>()
        archive.path shouldBe Path.of("/tmp/img.tar.gz")
        archive.tag shouldBe null

        val archiveWithTag = parseImageLocation("archive:/tmp/img.tar:app:1").shouldBeInstanceOf<ImageLocation.Archive>()
        archiveWithTag.path shouldBe Path.of("/tmp/img.tar")
        archiveWithTag.tag shouldBe "app:1"

        val archiveStdio = parseImageLocation("archive:-").shouldBeInstanceOf<ImageLocation.Archive>()
        archiveStdio.path shouldBe Path.of("-")
        archiveStdio.tag shouldBe null

        val bareStdio = parseImageLocation("-").shouldBeInstanceOf<ImageLocation.Archive>()
        bareStdio.path shouldBe Path.of("-")
        bareStdio.tag shouldBe null

        val daemon = parseImageLocation("docker-daemon:busybox:1.37").shouldBeInstanceOf<ImageLocation.DockerDaemonLoc>()
        daemon.reference.familiarString shouldBe "busybox:1.37"
    }

    @Test
    fun `parseImageLocation rejects empty path after prefix`() {
        shouldThrow<InvalidRequestException> { parseImageLocation("oci:") }
        shouldThrow<InvalidRequestException> { parseImageLocation("oci::tag") }
    }

    @Test
    fun `parseImageLocation auto-detects local archives and layout directories`(@TempDir dir: Path) {
        val tar = dir.resolve("app.tar").also { Files.writeString(it, "dummy") }
        parseImageLocation(tar.toString()).shouldBeInstanceOf<ImageLocation.Archive>().path shouldBe tar

        val ociDir = Files.createDirectory(dir.resolve("oci-layout-dir")).also {
            Files.writeString(it.resolve("oci-layout"), "{}")
        }
        parseImageLocation(ociDir.toString()).shouldBeInstanceOf<ImageLocation.OciDir>().path shouldBe ociDir

        val plainDir = Files.createDirectory(dir.resolve("plain-dir")).also {
            Files.writeString(it.resolve("manifest.json"), "{}")
        }
        parseImageLocation(plainDir.toString()).shouldBeInstanceOf<ImageLocation.DirLoc>().path shouldBe plainDir

        val newTar = dir.resolve("new-export.tar.gz")
        parseImageLocation(newTar.toString(), isDestination = true)
            .shouldBeInstanceOf<ImageLocation.Archive>().path shouldBe newTar

        val newOciDir = dir.resolve("new-oci-dir")
        parseImageLocation(newOciDir.toString(), isDestination = true)
            .shouldBeInstanceOf<ImageLocation.OciDir>().path shouldBe newOciDir
    }

    @Test
    fun `parseImageLocation keeps bare names as registry references even if a same-named local entry exists`() {
        // Gradle runs tests with the module directory as working directory: `src` is a directory without an
        // oci-layout and `smoke-test.sh` is a regular file, both of which also parse as Docker Hub references.
        Files.isDirectory(Path.of("src")) shouldBe true
        Files.isRegularFile(Path.of("smoke-test.sh")) shouldBe true

        parseImageLocation("src", isDestination = true).shouldBeInstanceOf<ImageLocation.RegistryRefLoc>()
        parseImageLocation("smoke-test.sh", isDestination = true).shouldBeInstanceOf<ImageLocation.RegistryRefLoc>()
        parseImageLocation("smoke-test.sh").shouldBeInstanceOf<ImageLocation.RegistryRefLoc>()
    }

    @Test
    fun `parseImageLocation refuses to clobber existing non-layout directories and non-archive files`(@TempDir dir: Path) {
        val sourceDir = Files.createDirectory(dir.resolve("node")).also { Files.writeString(it.resolve("index.js"), "x") }
        shouldThrow<InvalidRequestException> {
            parseImageLocation(sourceDir.toString(), isDestination = true)
        }.message shouldContain "oci:"

        val binary = dir.resolve("app").also { Files.writeString(it, "binary") }
        shouldThrow<InvalidRequestException> {
            parseImageLocation(binary.toString(), isDestination = true)
        }.message shouldContain "archive:"

        val emptyDir = Files.createDirectory(dir.resolve("empty"))
        parseImageLocation(emptyDir.toString(), isDestination = true)
            .shouldBeInstanceOf<ImageLocation.OciDir>().path shouldBe emptyDir
    }

    @Test
    fun `parseImageLocation rejects bzip2 archive destinations instead of writing an uncompressed tar`(@TempDir dir: Path) {
        shouldThrow<InvalidRequestException> {
            parseImageLocation(dir.resolve("alpine.tar.bz2").toString(), isDestination = true)
        }.message shouldContain "bzip2 is not supported"

        shouldThrow<InvalidRequestException> {
            parseImageLocation("alpine.tbz2", isDestination = true)
        }.message shouldContain "bzip2 is not supported"

        shouldThrow<InvalidRequestException> {
            parseImageLocation("archive:${dir.resolve("alpine.tar.bz2")}", isDestination = true)
        }.message shouldContain "bzip2 is not supported"

        val existing = dir.resolve("existing.tar.bz2").also { Files.writeString(it, "dummy") }
        shouldThrow<InvalidRequestException> {
            parseImageLocation("archive:$existing", isDestination = true)
        }.message shouldContain "bzip2 is not supported"
    }

    @Test
    fun `xz archive names are archives, rejected as destinations instead of read as Docker Hub references`(@TempDir dir: Path) {
        for (name in listOf("out.tar.xz", "out.txz", "backup/OUT.TAR.XZ", "archive:out.tar.xz")) {
            shouldThrow<InvalidRequestException> { parseImageLocation(name, isDestination = true) }.message shouldContain
                "xz is not supported"
        }
        shouldThrow<OperationFailedException> { parseImageLocation("missing.tar.xz") }.message shouldContain
            "local archive or path not found"
        val existing = Files.write(dir.resolve("image.txz"), XZ_MAGIC)
        parseImageLocation(existing.toString()).shouldBeInstanceOf<ImageLocation.Archive>().path shouldBe existing
    }

    @Test
    fun `an xz or bzip2 compressed source archive is reported as not supported, not as a corrupt tar`(@TempDir dir: Path) {
        val xz = Files.write(dir.resolve("image.tar.xz"), XZ_MAGIC + ByteArray(64))
        val bzip2 = Files.write(dir.resolve("image.tar"), "BZh91AY&SY".toByteArray() + ByteArray(64))
        for ((archive, compression) in listOf(xz to "xz", bzip2 to "bzip2")) {
            shouldThrow<OperationFailedException> {
                openArchive(archive, { "streamed" }, { "by path" })
            }.message shouldContain "$compression compressed archives are not supported"
        }

        val plain = Files.write(dir.resolve("plain.tar"), ByteArray(64))
        openArchive(plain, { "streamed" }, { "by path" }) shouldBe "by path"
    }

    @Test
    fun `parseImageLocation suggests fixes for transport typos and missing local tar paths`() {
        shouldThrow<InvalidRequestException> {
            parseImageLocation("archieve:backend.tar")
        }.message shouldContain "archive:"

        shouldThrow<OperationFailedException> {
            parseImageLocation("missing-image-5.0.4.tar")
        }.message shouldContain "local archive or path not found"
    }

    @Test
    fun `parseImageLocation detects Windows-style local paths that do not exist yet`() {
        val drivePath = "C:\\out\\alpine.tar"
        parseImageLocation(drivePath, isDestination = true)
            .shouldBeInstanceOf<ImageLocation.Archive>().path shouldBe Path.of(drivePath)
        parseImageLocation("D:/out/alpine.tar.gz", isDestination = true)
            .shouldBeInstanceOf<ImageLocation.Archive>()
        parseImageLocation(".\\layout", isDestination = true)
            .shouldBeInstanceOf<ImageLocation.OciDir>().path shouldBe Path.of(".\\layout")
        parseImageLocation("..\\layout", isDestination = true).shouldBeInstanceOf<ImageLocation.OciDir>()
        parseImageLocation("C:\\out\\layout", isDestination = true).shouldBeInstanceOf<ImageLocation.OciDir>()

        shouldThrow<OperationFailedException> {
            parseImageLocation("C:\\missing\\alpine.tar")
        }.message shouldContain "local archive or path not found"
        shouldThrow<OperationFailedException> {
            parseImageLocation(".\\missing-layout")
        }.message shouldContain "local archive or path not found"

        // Registry references with a port must still be treated as references.
        parseImageLocation("localhost:5000/app.tar", isDestination = true).shouldBeInstanceOf<ImageLocation.RegistryRefLoc>()
    }

    @Test
    fun `parseImageLocation keeps a Windows drive in archive and oci paths`() {
        val archive = parseImageLocation("archive:C:\\out\\alpine.tar", isDestination = true)
            .shouldBeInstanceOf<ImageLocation.Archive>()
        archive.path shouldBe Path.of("C:\\out\\alpine.tar")
        archive.tag shouldBe null

        val tagged = parseImageLocation("archive:D:/out/alpine.tar:alpine:3.21", isDestination = true)
            .shouldBeInstanceOf<ImageLocation.Archive>()
        tagged.path shouldBe Path.of("D:/out/alpine.tar")
        tagged.tag shouldBe "alpine:3.21"

        val oci = parseImageLocation("oci:C:\\layouts\\alpine:v1", isDestination = true).shouldBeInstanceOf<ImageLocation.OciDir>()
        oci.path shouldBe Path.of("C:\\layouts\\alpine")
        oci.tag?.value shouldBe "v1"
    }

    @Test
    fun `buildInspectOutput produces Skopeo JSON fields`() {
        val digest = Digest.parse("sha256:" + "a".repeat(64))
        val layerDigest = Digest.parse("sha256:" + "b".repeat(64))
        val manifest = ImageManifest(
            config = Descriptor(MediaTypes.OCI_CONFIG, digest, 128L),
            layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, layerDigest, 4096L)),
        )
        val config = ImageConfig(architecture = "amd64", os = "linux", created = "2026-01-01T00:00:00Z")
        val output = buildInspectOutput("docker.io/library/alpine", digest, manifest, config, listOf("3.21"))
        val json = CliJson.encodeToString(InspectOutput.serializer(), output)
        json shouldContain "\"Name\": \"docker.io/library/alpine\""
        json shouldContain "\"Digest\": \"${digest}\""
        json shouldContain "\"Architecture\": \"amd64\""
        json shouldContain "\"LayersData\""
    }

    @Test
    fun `buildInspectOutput prints Variant like Skopeo and a null Created when the config has none`() {
        val digest = Digest.parse("sha256:" + "a".repeat(64))
        val manifest = ImageManifest(config = Descriptor(MediaTypes.OCI_CONFIG, digest, 128L), layers = emptyList())

        val arm = ImageConfig(architecture = "arm", os = "linux", variant = "v7", created = "2026-01-01T00:00:00Z")
        val armJson = Json.parseToJsonElement(
            CliJson.encodeToString(InspectOutput.serializer(), buildInspectOutput("app", digest, manifest, arm, emptyList())),
        ).jsonObject
        armJson["Variant"]?.jsonPrimitive?.content shouldBe "v7"
        armJson["Created"]?.jsonPrimitive?.content shouldBe "2026-01-01T00:00:00Z"
        armJson.keys.toList().let { it.indexOf("Variant") shouldBe it.indexOf("Architecture") + 1 }

        val plain = ImageConfig(architecture = "amd64", os = "linux")
        val plainJson = Json.parseToJsonElement(
            CliJson.encodeToString(InspectOutput.serializer(), buildInspectOutput("app", digest, manifest, plain, emptyList())),
        ).jsonObject
        plainJson.containsKey("Variant") shouldBe false
        plainJson["Created"] shouldBe JsonNull
    }

    @Test
    fun `ProgressRenderer formats byte sizes cleanly`() {
        ProgressRenderer.formatBytes(0) shouldBe "0 B"
        ProgressRenderer.formatBytes(512) shouldBe "512 B"
        ProgressRenderer.formatBytes(2048) shouldBe "2.0 KiB"
        ProgressRenderer.formatBytes(5 * 1024 * 1024) shouldBe "5.0 MiB"
    }

    @Test
    fun `ProgressRenderer promotes values that round up to 1024 into the next unit`() {
        ProgressRenderer.formatBytes(1023) shouldBe "1023 B"
        ProgressRenderer.formatBytes(1_048_524) shouldBe "1023.9 KiB"
        ProgressRenderer.formatBytes(1_048_575) shouldBe "1.0 MiB"
        ProgressRenderer.formatBytes(1_073_741_823) shouldBe "1.0 GiB"
        ProgressRenderer.formatBytes(1_048_576) shouldBe "1.0 MiB"
        ProgressRenderer.formatSummary(1, 1, 1_048_575L, "pulled") shouldBe
            "  1 manifest, 1 blob, 1.0 MiB (1048575 bytes) pulled"
    }

    @Test
    fun `ProgressRenderer formats transfer summary with human-readable and raw byte counts`() {
        ProgressRenderer.formatSummary(5, 39, 0L, "pulled") shouldBe
            "  5 manifests, 39 blobs, 0 B (0 bytes) pulled"
        ProgressRenderer.formatSummary(1, 3, 1_572_864L, "copied") shouldBe
            "  1 manifest, 3 blobs, 1.5 MiB (1572864 bytes) copied"
    }

    @Test
    fun `sortTagsNewestFirst orders latest and semver tags descending`() {
        val sorted = sortTagsNewestFirst(
            listOf("3.5.0", "5.3.0-alpha.2", "4.11.0", "latest", "5.3.0", "4.1.2", "dev"),
        )
        sorted shouldBe listOf("latest", "5.3.0", "5.3.0-alpha.2", "4.11.0", "4.1.2", "3.5.0", "dev")
    }

    @Test
    fun `detectAppBuildStartIndex finds boundary from buildkit or timestamp gap`() {
        val rows = listOf(
            HistoryRow(1, "1970-01-01T00:00:00Z", false, "bazel build @trixie//base"),
            HistoryRow(2, "2026-12-03T14:25:36Z", true, "ENV JAVA_HOME=/jre"),
            HistoryRow(3, "2026-12-03T14:25:36Z", false, "COPY app.jar /app.jar # buildkit"),
        )
        detectAppBuildStartIndex(rows) shouldBe 1
    }

    @Test
    fun `classifyAttestation identifies sbom, provenance, cache, and signature`() {
        classifyAttestation("https://spdx.dev/Document", "application/vnd.in-toto+json", null) shouldBe "sbom"
        classifyAttestation(null, "application/vnd.cyclonedx+json", null) shouldBe "sbom"
        classifyAttestation("https://slsa.dev/provenance/v1", "application/vnd.in-toto+json", null) shouldBe "provenance"
        classifyAttestation("https://mobyproject.org/buildkit@v1#cache", null, null) shouldBe "cache"
        classifyAttestation(null, null, "application/vnd.dev.sigstore.bundle.v0.3+json") shouldBe "signature"
    }

    @Test
    fun `renderInspectPlain outputs OCI metadata, maintainer, and the attestations tagged by kind`() {
        val fullDigest = "sha256:" + "a".repeat(64)
        val view = InspectViewData(
            repository = "ghcr.io/example/app",
            reference = "ghcr.io/example/app:1.0.0",
            digest = fullDigest,
            selectedManifestDigest = fullDigest,
            isIndex = false,
            mediaType = MediaTypes.OCI_MANIFEST,
            configDigest = "sha256:" + "b".repeat(64),
            configSizeBytes = 123,
            architecture = "amd64",
            os = "linux",
            platformSelection = "auto-selected",
            created = "2026-01-01T00:00:00Z",
            totalSizeBytes = 456,
            layers = emptyList(),
            history = emptyList(),
            repoTags = listOf("1.0.0"),
            platforms = emptyList(),
            labels = mapOf(
                "org.opencontainers.image.title" to "My App",
                "org.opencontainers.image.version" to "1.0.0",
                "org.opencontainers.image.authors" to "team@example.com",
            ),
            annotations = emptyMap(),
            env = emptyList(),
            entrypoint = emptyList(),
            cmd = emptyList(),
            workingDir = null,
            user = null,
            exposedPorts = emptyList(),
            author = "Alice <alice@example.com>",
            attestations = listOf(
                AttestationBlob(
                    kind = "sbom",
                    mediaType = "application/vnd.in-toto+json",
                    predicateType = "https://spdx.dev/Document",
                    digest = "sha256:" + "c".repeat(64),
                ),
                AttestationBlob(
                    kind = "cache",
                    mediaType = "application/vnd.buildkit.cacheconfig.v0",
                    predicateType = null,
                    digest = "sha256:" + "d".repeat(64),
                ),
            ),
        )
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf))
            CliTables.renderInspectPlain(view)
        } finally {
            System.setOut(prev)
        }
        val text = buf.toString()
        text shouldContain "Title: My App"
        text shouldContain "Version: 1.0.0"
        text shouldContain "Maintainer: Alice <alice@example.com> · team@example.com"
        text shouldContain "Attestation[sbom]: sha256:${"c".repeat(64)} application/vnd.in-toto+json https://spdx.dev/Document"
        text shouldContain "Attestation[cache]: sha256:${"d".repeat(64)} application/vnd.buildkit.cacheconfig.v0"
        text shouldNotContain "spdxVersion"
    }

    @Test
    fun `plain and rich inspect show the whole runtime config, an unset user as the default root`() {
        val fullDigest = "sha256:" + "a".repeat(64)
        val view = InspectViewData(
            repository = "docker.io/library/postgres",
            reference = "docker.io/library/postgres:17",
            digest = fullDigest,
            selectedManifestDigest = fullDigest,
            isIndex = false,
            mediaType = MediaTypes.OCI_MANIFEST,
            configDigest = "sha256:" + "b".repeat(64),
            configSizeBytes = 1,
            architecture = "amd64",
            os = "linux",
            platformSelection = "auto-selected",
            created = "2026-01-01T00:00:00Z",
            totalSizeBytes = 1,
            layers = emptyList(),
            history = emptyList(),
            repoTags = emptyList(),
            platforms = emptyList(),
            labels = emptyMap(),
            annotations = emptyMap(),
            env = emptyList(),
            entrypoint = listOf("docker-entrypoint.sh"),
            cmd = listOf("postgres"),
            workingDir = "/",
            user = null,
            exposedPorts = listOf("5432/tcp"),
            volumes = listOf("/var/lib/postgresql/data"),
            stopSignal = "SIGINT",
        )
        fun render(block: () -> Unit): String {
            val buf = ByteArrayOutputStream()
            val prev = System.out
            try {
                System.setOut(PrintStream(buf, true, Charsets.UTF_8))
                block()
            } finally {
                System.setOut(prev)
            }
            return buf.toString(Charsets.UTF_8)
        }

        val plain = render { CliTables.renderInspectPlain(view) }
        plain.lines() shouldContainAll listOf(
            "User: root (default)",
            "WorkingDir: /",
            "Entrypoint: docker-entrypoint.sh",
            "Cmd: postgres",
            "ExposedPorts: 5432/tcp",
            "Volumes: /var/lib/postgresql/data",
            "StopSignal: SIGINT",
        )
        val rich = render { CliTables.renderInspect(view) }
        rich shouldContain "Runtime Config"
        rich shouldContain "root (default)"
        rich shouldContain "/var/lib/postgresql/data"
        rich shouldContain "SIGINT"
        // the manifest tree fits the terminal: short digests where full ones would run past its edge
        val width = reportWidth(stdoutTerminal)
        rich.lines().filter { "── config (" in it }.forEach { line ->
            line.replace(Regex("\u001B\\[[0-9;]*m"), "").length shouldBeLessThanOrEqual width
        }
        if (width < 120) rich shouldContain "(manifest aaaaaaaaaaaa · linux/amd64)"

        // a description with line breaks reads as one paragraph in the rich view
        val described = render {
            CliTables.renderInspect(view.copy(labels = mapOf("org.opencontainers.image.description" to "The image.\n\nIt runs.\n")))
        }
        described shouldContain "The image. It runs."
        described shouldNotContain "\\x0a"
    }

    @Test
    fun `renderInspectPlain escapes terminal control sequences from registry-supplied strings`() {
        val esc = "\u001b"
        val bel = "\u0007"
        val csi = "\u009b"
        val view = InspectViewData(
            repository = "ghcr.io/example/app",
            reference = "ghcr.io/example/app:1.0.0",
            digest = "sha256:" + "a".repeat(64),
            selectedManifestDigest = "sha256:" + "a".repeat(64),
            isIndex = false,
            mediaType = MediaTypes.OCI_MANIFEST,
            configDigest = "sha256:" + "b".repeat(64),
            configSizeBytes = 1,
            architecture = "amd64",
            os = "linux",
            platformSelection = "auto-selected",
            created = "2026-01-01T00:00:00Z",
            totalSizeBytes = 1,
            layers = emptyList(),
            history = listOf(HistoryRow(0, "2026-01-01T00:00:00Z", true, "RUN x$esc[1A$esc[2K\rDigest: forged")),
            repoTags = emptyList(),
            platforms = emptyList(),
            labels = mapOf("x" to "$esc]52;c;aGk=$bel$esc[2J", "org.opencontainers.image.title" to "T${csi}2J"),
            annotations = mapOf("a" to "line1\nDigest: forged"),
            env = listOf("E=$esc[31mred"),
            entrypoint = emptyList(),
            cmd = emptyList(),
            workingDir = null,
            user = null,
            exposedPorts = emptyList(),
            attestations = listOf(
                AttestationBlob("sbom", "application/json$esc[2J", null, "sha256:" + "c".repeat(64)),
            ),
        )
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, Charsets.UTF_8))
            CliTables.renderInspectPlain(view)
        } finally {
            System.setOut(prev)
        }
        val text = buf.toString(Charsets.UTF_8)
        text.none { it == '\u001b' || it == '\u0007' || it == '\r' || it in '\u0080'..'\u009f' } shouldBe true
        text shouldContain """Label: x=\x1b]52;c;aGk=\x07\x1b[2J"""
        text shouldContain """Title: T\x9b2J"""
        text shouldContain """Env: E=\x1b[31mred"""
        text shouldContain """Annotation: a=line1\x0aDigest: forged"""
        text.lines().count { it.startsWith("Digest:") } shouldBe 1
        text shouldContain """Attestation[sbom]: sha256:${"c".repeat(64)} application/json\x1b[2J"""
    }

    @Test
    fun `rich inspect and ls tables escape terminal control characters from registry-supplied strings`() {
        val esc = "\u001b"
        val bel = "\u0007"
        val csi = "\u009b"
        val bs = "\b\b"
        val hostile = "ok${csi}2J$bs$bel$esc]0;pwned$bel"
        val view = InspectViewData(
            repository = "ghcr.io/example/app$csi",
            reference = "ghcr.io/example/app:1.0.0$csi",
            digest = "sha256:" + "a".repeat(64),
            selectedManifestDigest = "sha256:" + "a".repeat(64),
            isIndex = true,
            mediaType = MediaTypes.OCI_INDEX,
            configDigest = "sha256:" + "b".repeat(64),
            configSizeBytes = 1,
            architecture = "amd64$csi",
            os = "linux",
            platformSelection = "auto-selected",
            created = "2026$hostile",
            totalSizeBytes = 2,
            layers = listOf(LayerRow(0, "sha256:" + "d".repeat(64), MediaTypes.OCI_LAYER_TAR_GZIP, 2)),
            history = listOf(HistoryRow(0, "x$hostile", false, "RUN $hostile")),
            repoTags = listOf("tag$hostile"),
            platforms = listOf(PlatformRow("linux/amd64$hostile", "sha256:" + "a".repeat(64), 1, "m$hostile")),
            labels = mapOf("k$hostile" to "v$hostile", "org.opencontainers.image.description" to hostile),
            annotations = mapOf("a" to hostile, "org.opencontainers.image.base.name" to hostile),
            env = listOf("E=$hostile"),
            entrypoint = listOf("/bin/sh$hostile"),
            cmd = listOf("-c$hostile"),
            workingDir = "/w$hostile",
            user = "u$hostile",
            exposedPorts = listOf("80$hostile"),
            author = "me$hostile",
            attestations = listOf(AttestationBlob("sbom", "application/json$hostile", "p$hostile", "sha256:" + "c".repeat(64))),
        )
        val tags = listOf(
            TagRow(
                "v1$hostile", "sha256:" + "a".repeat(64), "linux/amd64$hostile", 1, 1, "c$hostile", mapOf("l" to hostile),
                mapOf(
                    "a" to hostile,
                ),
                listOf("E=$hostile"),
            ),
        )
        val catalog = listOf(CatalogRow(1, "repo$hostile", 1, listOf("t$hostile"), "sha256:x", "p$hostile", 1, "c$hostile"))
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, Charsets.UTF_8))
            CliTables.renderInspect(view)
            CliTables.renderTagsTable("ghcr.io/example/app$hostile", tags, wide = true, totalTags = 1)
            CliTables.renderCatalogTable("ghcr.io$hostile", catalog, wide = true, totalRepos = 1)
            CliTables.renderCatalogTable("ghcr.io", catalog, wide = false, totalRepos = 1)
        } finally {
            System.setOut(prev)
        }
        val text = buf.toString(Charsets.UTF_8)
        text.filter { it != '\n' && (it < ' ' || it in '\u007f'..'\u009f') } shouldBe ""
        text shouldContain "ok\\x9b2J"
    }

    @Test
    fun `sanitizeForTerminal keeps tabs and optionally newlines but escapes other control characters`() {
        sanitizeForTerminal("a\tb\u001b[0m\u007f", keepTabs = true) shouldBe "a\tb\\x1b[0m\\x7f"
        sanitizeForTerminal("a\tb") shouldBe "a\\x09b"
        sanitizeForTerminal("a\tb\r\nc", whitespaceAsSpace = true) shouldBe "a b  c"
        sanitizeForTerminal("a\nb", keepNewlines = true) shouldBe "a\nb"
        sanitizeForTerminal("a\nb") shouldBe "a\\x0ab"
    }

    @Test
    fun `PlatformOptions defaults to current platform and supports repeatable --platform and --all`() {
        class Cmd : CoreCliktCommand() {
            val platform by PlatformOptions()
            override fun run() = Unit
        }

        val defaultCmd = Cmd().apply { parse(emptyList()) }
        // this machine's platform on Linux, else Linux on its architecture
        defaultCmd.platform.toFilter().toString() shouldBe PlatformFilter.host(defaultPlatform()).toString()
        defaultCmd.platform.toFilter(all = true).toString() shouldBe PlatformFilter.all().toString()

        val singleCmd = Cmd().apply { parse(listOf("--platform", "linux/arm64")) }
        singleCmd.platform.toFilter().toString() shouldBe PlatformFilter.single(Platform.parse("linux/arm64")).toString()

        val multiCmd = Cmd().apply { parse(listOf("--platform", "linux/amd64", "--platform", "linux/arm64")) }
        multiCmd.platform.toFilter().toString() shouldBe
            PlatformFilter.matching(Platform.parse("linux/amd64"), Platform.parse("linux/arm64")).toString()

        shouldThrow<UsageError> {
            multiCmd.platform.toFilter(all = true)
        }
    }

    @Test
    fun `PlatformOptions splits comma separated --platform values`() {
        class Cmd : CoreCliktCommand() {
            val platform by PlatformOptions()
            override fun run() = Unit
        }

        val cmd = Cmd().apply { parse(listOf("--platform", "linux/amd64,linux/arm64", "--platform", "linux/arm/v7")) }
        cmd.platform.toFilter().toString() shouldBe
            PlatformFilter.matching(Platform.parse("linux/amd64"), Platform.parse("linux/arm64"), Platform.parse("linux/arm/v7"))
                .toString()
        shouldThrow<UsageError> { cmd.platform.selectedPlatform() }

        val single = Cmd().apply { parse(listOf("--platform", "linux/arm64,")) }
        single.platform.selectedPlatform() shouldBe Platform.parse("linux/arm64")
    }

    private companion object {
        val XZ_MAGIC = byteArrayOf(0xfd.toByte(), '7'.code.toByte(), 'z'.code.toByte(), 'X'.code.toByte(), 'Z'.code.toByte(), 0)
    }
}
