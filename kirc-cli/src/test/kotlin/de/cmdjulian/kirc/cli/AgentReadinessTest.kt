package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.KircVersion
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream

class AgentReadinessTest {
    @Test
    fun `isJsonRequested detects json flags and aliases`() {
        isJsonRequested(arrayOf("copy", "--json", "a", "b"), GlobalCliConfig()).shouldBeTrue()
        isJsonRequested(arrayOf("version", "--output-format", "json"), GlobalCliConfig()).shouldBeTrue()
        isJsonRequested(arrayOf("update", "--output-format=json"), GlobalCliConfig()).shouldBeTrue()
        isJsonRequested(arrayOf("list-tags", "ghcr.io/org/app"), GlobalCliConfig()).shouldBeTrue()
        isJsonRequested(arrayOf("version"), GlobalCliConfig(json = true)).shouldBeTrue()

        isJsonRequested(arrayOf("version"), GlobalCliConfig()).shouldBeFalse()
        isJsonRequested(arrayOf("version", "--output-format", "text"), GlobalCliConfig()).shouldBeFalse()
    }

    @Test
    fun `runCli emits structured JSON error for usage errors and execution errors`(@TempDir dir: Path): Unit = runBlocking {
        val errBuf = ByteArrayOutputStream()
        val code = runCli(arrayOf("frobnicate", "--json"), PrintStream(errBuf, true, StandardCharsets.UTF_8))
        code shouldBe 2
        val parsed = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf.toString(StandardCharsets.UTF_8).trim())
        parsed.error shouldBe "usage_error"
        parsed.exitCode shouldBe 2
        parsed.message.isNotBlank().shouldBeTrue()

        val errBuf2 = ByteArrayOutputStream()
        val authfile = dir.resolve("config.json")
        val code2 = runCli(
            arrayOf("--json", "--no-input", "login", "--authfile", authfile.toString(), "localhost:1"),
            PrintStream(errBuf2, true, StandardCharsets.UTF_8),
        )
        code2 shouldBe 1
        val parsed2 = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf2.toString(StandardCharsets.UTF_8).trim())
        parsed2.error shouldBe "execution_error"
        parsed2.exitCode shouldBe 1
        parsed2.message shouldContain "--no-input"
    }

    @Test
    fun `runCli emits structured JSON error for missing file and help stays exit 0`(@TempDir dir: Path): Unit = runBlocking {
        val missing = dir.resolve("missing.tar")
        val errBuf = ByteArrayOutputStream()
        val code = runCli(arrayOf("inspect", "--json", "archive:$missing"), PrintStream(errBuf, true, StandardCharsets.UTF_8))
        code shouldBe 1
        val parsed = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf.toString(StandardCharsets.UTF_8).trim())
        parsed.error shouldBe "file_not_found"
        parsed.exitCode shouldBe 1
        parsed.message shouldContain "missing.tar"

        val helpErrBuf = ByteArrayOutputStream()
        val helpCode = runCli(arrayOf("version", "--help", "--json"), PrintStream(helpErrBuf, true, StandardCharsets.UTF_8))
        helpCode shouldBe 0
        helpErrBuf.toString(StandardCharsets.UTF_8).shouldBeEmpty()
    }

    @Test
    fun `runCli emits structured JSON error for registry 404 not found`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val errBuf = ByteArrayOutputStream()
            val code = runCli(
                arrayOf("inspect", "--json", "--insecure", "${registry.authority}/missing/repo:1"),
                PrintStream(errBuf, true, StandardCharsets.UTF_8),
            )
            code shouldBe 1
            val parsed = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf.toString(StandardCharsets.UTF_8).trim())
            parsed.error shouldBe "not_found"
            parsed.exitCode shouldBe 1
            parsed.hint.shouldNotBeNull() shouldContain "does not exist"
        }
    }

    @Test
    fun `version supports --json, --output-format json, and global --json`(): Unit = runBlocking {
        val out1 = captureStdout { KircCli().parse(listOf("version", "--json")) }
        val v1 = CliJson.decodeFromString(VersionOutput.serializer(), out1)
        v1.version shouldBe CliVersion.VERSION
        v1.kircVersion shouldBe KircVersion.VERSION

        val out2 = captureStdout { KircCli().parse(listOf("--json", "version")) }
        CliJson.decodeFromString(VersionOutput.serializer(), out2) shouldBe v1

        val out3 = captureStdout { KircCli().parse(listOf("version", "--output-format", "json")) }
        CliJson.decodeFromString(VersionOutput.serializer(), out3) shouldBe v1
    }

    @Test
    fun `update --check supports --json`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        Files.writeString(binFile, "old")
        val assetBytes = "new".encodeToByteArray()
        withMockUpdateServer(assetName = "kirc-linux-amd64", assetBytes = assetBytes, latestTag = "v2.5.0") { baseUrl ->
            val out = captureStdout {
                UpdateCommand(
                    githubApiBase = baseUrl,
                    currentVersionProvider = { "2.0.0" },
                    targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
                ).parse(listOf("--check", "--json"))
            }
            val parsed = CliJson.decodeFromString(UpdateOutput.serializer(), out)
            parsed.currentVersion shouldBe "2.0.0"
            parsed.latestVersion shouldBe "2.5.0"
            parsed.updateAvailable.shouldBeTrue()
            parsed.updated.shouldBeFalse()
        }
    }

    @Test
    fun `dry-run and json work cleanly on delete, tag, copy, mutate, and index create`(@TempDir dir: Path): Unit = runBlocking {
        val delOut = captureStdout { DeleteCommand().parse(listOf("--dry-run", "--json", "ghcr.io/org/app:1")) }
        val del = CliJson.decodeFromString(DeleteOutput.serializer(), delOut)
        del.target shouldBe "ghcr.io/org/app:1"
        del.transport shouldBe "docker"
        del.deleted.shouldBeFalse()
        del.dryRun.shouldBeTrue()

        val delDaemonText = captureStdout { DeleteCommand().parse(listOf("--dry-run", "docker-daemon:app:1")) }
        delDaemonText shouldContain "DRY-RUN"
        delDaemonText shouldContain "docker-daemon"

        shouldThrow<UsageError> { DeleteCommand().parse(listOf("--dry-run", "oci:./layout")) }

        val tagOut = captureStdout { TagCommand().parse(listOf("--dry-run", "--json", "ghcr.io/org/app:1", "v2")) }
        val tag = CliJson.decodeFromString(TagOutput.serializer(), tagOut)
        tag.source shouldBe "ghcr.io/org/app:1"
        tag.destination shouldBe "ghcr.io/org/app:v2"
        tag.dryRun.shouldBeTrue()
        shouldThrow<UsageError> { TagCommand().parse(listOf("--dry-run", "ghcr.io/org/app:1", "bad tag!")) }

        val copyOut = captureStdout { CopyCommand().parse(listOf("--dry-run", "--json", "alpine:3.21", "ghcr.io/org/alpine:3.21")) }
        val copy = CliJson.decodeFromString(CopyOutput.serializer(), copyOut)
        copy.action shouldBe "dry-run"
        copy.dryRun.shouldBeTrue()
        shouldThrow<UsageError> { CopyCommand().parse(listOf("--json", "alpine:3.21", "-")) }

        val sbom = dir.resolve("sbom.json").also { Files.writeString(it, "{}") }
        val mutOut = captureStdout {
            MutateCommand().parse(
                listOf("--dry-run", "--json", "-l", "a=1", "-e", "B=2", "--attach", sbom.toString(), "ghcr.io/org/app:1"),
            )
        }
        val mut = CliJson.decodeFromString(MutateOutput.serializer(), mutOut)
        mut.source shouldBe "ghcr.io/org/app:1"
        mut.dryRun.shouldBeTrue()
        shouldThrow<UsageError> { MutateCommand().parse(listOf("--dry-run", "-l", "broken", "ghcr.io/org/app:1")) }

        val idxOut = captureStdout {
            IndexCommand().parse(
                listOf("create", "--dry-run", "--json", "ghcr.io/org/app:multi", "ghcr.io/org/app:amd64", "ghcr.io/org/app:arm64"),
            )
        }
        val idx = CliJson.decodeFromString(IndexCreateOutput.serializer(), idxOut)
        idx.destination shouldBe "ghcr.io/org/app:multi"
        idx.manifestsCount shouldBe 2
        idx.dryRun.shouldBeTrue()
    }

    @Test
    fun `copy --json emits structured receipt and global -q suppresses stderr`(@TempDir dir: Path): Unit = runBlocking {
        val srcLayout = createMinimalOciLayout(dir.resolve("src-layout"))
        val destDir = dir.resolve("dest-dir")
        val errBuf = ByteArrayOutputStream()
        val prevErr = System.err
        val out = try {
            System.setErr(PrintStream(errBuf, true, StandardCharsets.UTF_8))
            captureStdout {
                KircCli().parse(listOf("-q", "copy", "--json", "oci:$srcLayout", "dir:$destDir"))
            }
        } finally {
            System.setErr(prevErr)
        }
        val receipt = CliJson.decodeFromString(CopyOutput.serializer(), out)
        receipt.action shouldBe "copied"
        receipt.dryRun.shouldBeFalse()
        receipt.manifests shouldBe 1
        receipt.blobs shouldBe 2
        errBuf.toString(StandardCharsets.UTF_8).shouldBeEmpty()
    }

    @Test
    fun `tag, mutate, index create, sync, and delete emit structured JSON receipts against mock registry`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            registry.seedImage("app", "v2", Platform("linux", "arm64"))

            val tagOut = captureStdout {
                TagCommand().parse(listOf("--json", "--insecure", "${registry.authority}/app:v1", "latest"))
            }
            val tagReceipt = CliJson.decodeFromString(TagOutput.serializer(), tagOut)
            tagReceipt.destination shouldBe "${registry.authority}/app:latest"
            tagReceipt.digest.shouldNotBeNull() shouldContain "sha256:"
            tagReceipt.dryRun.shouldBeFalse()

            val mutOut = captureStdout {
                MutateCommand().parse(
                    listOf(
                        "--json",
                        "--insecure",
                        "-l",
                        "env=prod",
                        "-t",
                        "${registry.authority}/app:mutated",
                        "${registry.authority}/app:v1",
                    ),
                )
            }
            val mutReceipt = CliJson.decodeFromString(MutateOutput.serializer(), mutOut)
            mutReceipt.destination shouldBe "${registry.authority}/app:mutated"
            mutReceipt.digest.shouldNotBeNull() shouldContain "sha256:"

            val idxOut = captureStdout {
                IndexCommand().parse(
                    listOf(
                        "create",
                        "--json",
                        "--insecure",
                        "${registry.authority}/app:multi",
                        "${registry.authority}/app:v1",
                        "${registry.authority}/app:v2",
                    ),
                )
            }
            val idxReceipt = CliJson.decodeFromString(IndexCreateOutput.serializer(), idxOut)
            idxReceipt.manifestsCount shouldBe 2
            idxReceipt.digest.shouldNotBeNull() shouldContain "sha256:"

            val syncDryOut = captureStdout {
                SyncCommand().parse(
                    listOf(
                        "--dry-run",
                        "--json",
                        "--src-insecure",
                        "--tag-regex",
                        "^v1$",
                        "${registry.authority}/app",
                        "${registry.authority}/mirror",
                    ),
                )
            }
            val syncDry = CliJson.decodeFromString(SyncOutput.serializer(), syncDryOut)
            syncDry.dryRun.shouldBeTrue()
            syncDry.tags shouldHaveSize 1
            syncDry.tags.single().tag shouldBe "v1"

            val syncOut = captureStdout {
                SyncCommand().parse(
                    listOf(
                        "--json",
                        "--src-insecure",
                        "--dest-insecure",
                        "--tag-regex",
                        "^v1$",
                        "${registry.authority}/app",
                        "${registry.authority}/mirror",
                    ),
                )
            }
            val syncReceipt = CliJson.decodeFromString(SyncOutput.serializer(), syncOut)
            syncReceipt.dryRun.shouldBeFalse()
            syncReceipt.tags shouldHaveSize 1
            syncReceipt.tags.single().manifests shouldBe 1

            val delOut = captureStdout {
                DeleteCommand().parse(listOf("--json", "--insecure", "${registry.authority}/app:latest"))
            }
            val delReceipt = CliJson.decodeFromString(DeleteOutput.serializer(), delOut)
            delReceipt.deleted.shouldBeTrue()
            delReceipt.dryRun.shouldBeFalse()
        }
    }

    @Test
    fun `global --no-input prevents interactive prompts in login and dive`(@TempDir dir: Path): Unit = runBlocking {
        val authfile = dir.resolve("config.json").also { Files.writeString(it, "{}") }
        DockerConfig.of("reg.example", Credentials.basic("alice", "s3cret")).write(authfile)

        val loginJson = captureStdout {
            KircCli().parse(listOf("--json", "login", "--get-login", "--authfile", authfile.toString(), "reg.example"))
        }
        val loginOut = CliJson.decodeFromString(LoginOutput.serializer(), loginJson)
        loginOut.registry shouldBe "reg.example"
        loginOut.username shouldBe "alice"

        val logoutJson = captureStdout {
            KircCli().parse(listOf("--json", "logout", "--authfile", authfile.toString(), "reg.example"))
        }
        val logoutOut = CliJson.decodeFromString(LogoutOutput.serializer(), logoutJson)
        logoutOut.registry shouldBe "reg.example"
        logoutOut.loggedOut.shouldBeTrue()

        val errBuf = ByteArrayOutputStream()
        val code = runCli(
            arrayOf("--no-input", "--json", "login", "--authfile", authfile.toString(), "reg.example"),
            PrintStream(errBuf, true, StandardCharsets.UTF_8),
        )
        code shouldBe 1
        val errOut = CliJson.decodeFromString(CliErrorOutput.serializer(), errBuf.toString(StandardCharsets.UTF_8).trim())
        errOut.error shouldBe "execution_error"
        errOut.message shouldContain "--no-input"
    }

    @Test
    fun `ls --plain escapes control characters in registry-supplied tag and repository names`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.rawJson["/v2/app/tags/list"] =
                200 to """{"name":"app","tags":["v1\u001b]52;c;cm0gLXJmIH4=\u0007","\u009b2J\u001b[1;1Hlatest\nforged"]}"""
            registry.rawJson["/v2/_catalog"] = 200 to """{"repositories":["app\u001b[2J\u0008\u0008","b\u009d0;x\u0007"]}"""

            val tags = captureStdout { LsCommand().parse(listOf("--insecure", "--plain", "${registry.authority}/app")) }
            val repos = captureStdout { LsCommand().parse(listOf("--insecure", "--plain", registry.authority)) }

            for (out in listOf(tags, repos)) {
                out.filter { it != '\n' && (it < ' ' || it in '\u007f'..'\u009f') } shouldBe ""
                out.lines() shouldHaveSize 2
            }
            tags shouldContain "v1\\x1b]52;c;cm0gLXJmIH4=\\x07"
            repos shouldContain "app\\x1b[2J\\x08\\x08"
        }
    }

    @Test
    fun `runCli escapes control characters in error messages printed to the terminal`(@TempDir dir: Path): Unit = runBlocking {
        val layout = createMinimalOciLayout(dir.resolve("layout"), refName = "1\u001b]0;PWNED\u0007\u009b2J\rforged")
        val echoed = StringBuilder()
        val cli = KircCli().apply { context { echoMessage = { _, message, _, _ -> echoed.appendLine(message) } } }

        val code = runCli(arrayOf("copy", "oci:$layout:missing", "dir:${dir.resolve("out")}"), cli = cli)

        code shouldBe 2
        val text = echoed.toString()
        text shouldContain "no image named missing"
        text.filter { it != '\n' && (it < ' ' || it in '\u007f'..'\u009f') } shouldBe ""
        text shouldContain "1\\x1b]0;PWNED\\x07\\x9b2J\\x0dforged"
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

    private fun createMinimalOciLayout(dir: Path, refName: String = "1"): Path {
        val blobsDir = dir.resolve("blobs/sha256")
        Files.createDirectories(blobsDir)
        val layerBytes = ByteArrayOutputStream().also { raw ->
            GZIPOutputStream(raw).use { it.write("hello".toByteArray()) }
        }.toByteArray()
        val layerDigest = Digest.of(layerBytes)
        Files.write(blobsDir.resolve(layerDigest.hex), layerBytes)

        val configBytes = ImageConfig(architecture = "amd64", os = "linux").encode()
        val configDigest = Digest.of(configBytes)
        Files.write(blobsDir.resolve(configDigest.hex), configBytes)

        val manifestBytes = ImageManifest(
            schemaVersion = 2,
            mediaType = MediaTypes.OCI_MANIFEST,
            config = Descriptor(MediaTypes.OCI_CONFIG, configDigest, configBytes.size.toLong()),
            layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, layerDigest, layerBytes.size.toLong())),
        ).encode()
        val manifestDigest = Digest.of(manifestBytes)
        Files.write(blobsDir.resolve(manifestDigest.hex), manifestBytes)

        val indexBytes = ImageIndex(
            mediaType = MediaTypes.OCI_INDEX,
            manifests = listOf(
                Descriptor(
                    MediaTypes.OCI_MANIFEST,
                    manifestDigest,
                    manifestBytes.size.toLong(),
                    annotations = mapOf("org.opencontainers.image.ref.name" to refName),
                ),
            ),
        ).encode()
        Files.writeString(dir.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        Files.write(dir.resolve("index.json"), indexBytes)
        return dir
    }

    private suspend fun withMockUpdateServer(assetName: String, assetBytes: ByteArray, latestTag: String, block: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress(0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"
        val releaseJson = """
            {
              "tag_name": "$latestTag",
              "prerelease": false,
              "draft": false,
              "assets": [
                {"name": "$assetName", "size": ${assetBytes.size}, "browser_download_url": "$baseUrl/download/$assetName"}
              ]
            }
        """.trimIndent()
        server.createContext("/repos/cmdjulian/kirc/releases/latest") { ex ->
            val bytes = releaseJson.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block(baseUrl)
        } finally {
            server.stop(0)
        }
    }

    private class MockRegistry : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        private val proxy = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val manifests = ConcurrentHashMap<String, Pair<String, ByteArray>>()
        private val tagsByRepo = ConcurrentHashMap<String, MutableSet<String>>()
        private val blobs = ConcurrentHashMap<String, ByteArray>()
        private val uploads = ConcurrentHashMap<String, ByteArrayOutputStream>()

        /** JSON answers by request path, served before the seeded content (status to body). */
        val rawJson = ConcurrentHashMap<String, Pair<Int, String>>()

        val authority: String get() = "127.0.0.1:${proxy.localPort}"

        init {
            server.executor = Executors.newVirtualThreadPerTaskExecutor()
            server.createContext("/") { exchange -> exchange.use { handle(it) } }
            server.start()
            Thread.startVirtualThread {
                while (!proxy.isClosed) {
                    val client = runCatching { proxy.accept() }.getOrNull() ?: break
                    Thread.startVirtualThread { forwardPlainHttp(client) }
                }
            }
        }

        private fun forwardPlainHttp(client: Socket) {
            client.use { c ->
                val cin = c.getInputStream()
                val first = cin.read()
                // Reject TLS ClientHello (0x16) immediately so kirc falls back to http:// without a 30s timeout.
                if (first < 0 || first == 0x16) return
                Socket(InetAddress.getLoopbackAddress(), server.address.port).use { upstream ->
                    val uout = upstream.getOutputStream()
                    uout.write(first)
                    uout.flush()
                    val t1 =
                        Thread.startVirtualThread {
                            val _ = runCatching { cin.transferTo(uout) }
                            val _ = runCatching { upstream.shutdownOutput() }
                        }
                    val _ = runCatching { upstream.getInputStream().transferTo(c.getOutputStream()) }
                    val _ = runCatching { c.shutdownOutput() }
                    t1.join(1000)
                }
            }
        }

        fun seedImage(repo: String, tag: String, platform: Platform) {
            val layer = ByteArrayOutputStream().also { raw ->
                GZIPOutputStream(raw).use { it.write("layer-$tag".toByteArray()) }
            }.toByteArray()
            val layerDigest = Digest.of(layer)
            blobs["$repo/$layerDigest"] = layer

            val config = ImageConfig(architecture = platform.architecture, os = platform.os).encode()
            val configDigest = Digest.of(config)
            blobs["$repo/$configDigest"] = config

            val manifest = ImageManifest(
                schemaVersion = 2,
                mediaType = MediaTypes.OCI_MANIFEST,
                config = Descriptor(MediaTypes.OCI_CONFIG, configDigest, config.size.toLong()),
                layers = listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, layerDigest, layer.size.toLong())),
            ).encode()
            val manifestDigest = Digest.of(manifest)
            manifests["$repo/$manifestDigest"] = MediaTypes.OCI_MANIFEST to manifest
            manifests["$repo/$tag"] = MediaTypes.OCI_MANIFEST to manifest
            tagsByRepo.getOrPut(repo) { ConcurrentHashMap.newKeySet() } += tag
        }

        private fun handle(ex: HttpExchange) {
            val path = ex.requestURI.path
            rawJson[path]?.let { (status, json) ->
                val body = json.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(status, body.size.toLong())
                ex.responseBody.use { it.write(body) }
                return
            }
            if (path == "/v2/" || path == "/v2") {
                ex.sendResponseHeaders(200, -1)
                return
            }
            val rest = path.removePrefix("/v2/")
            when {
                rest.endsWith("/tags/list") -> {
                    val repo = rest.removeSuffix("/tags/list")
                    val tags = tagsByRepo[repo]?.sorted().orEmpty()
                    val body = """{"name":"$repo","tags":[${tags.joinToString(",") { "\"$it\"" }}]}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }

                "/manifests/" in rest -> handleManifest(ex, rest)

                "/blobs/uploads" in rest -> handleUpload(ex, rest)

                "/blobs/" in rest -> handleBlob(ex, rest)

                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        private fun handleManifest(ex: HttpExchange, rest: String) {
            val (repo, ref) = rest.split("/manifests/", limit = 2)
            when (ex.requestMethod) {
                "GET", "HEAD" -> {
                    val entry = manifests["$repo/$ref"] ?: return ex.sendResponseHeaders(404, -1)
                    val digest = Digest.of(entry.second).toString()
                    ex.responseHeaders.add("Content-Type", entry.first)
                    ex.responseHeaders.add("Docker-Content-Digest", digest)
                    ex.responseHeaders.add("Content-Length", entry.second.size.toString())
                    if (ex.requestMethod == "HEAD") {
                        ex.sendResponseHeaders(200, -1)
                    } else {
                        ex.sendResponseHeaders(200, entry.second.size.toLong())
                        ex.responseBody.use { it.write(entry.second) }
                    }
                }

                "PUT" -> {
                    val bytes = ex.requestBody.readAllBytes()
                    val mediaType = ex.requestHeaders.getFirst("Content-Type") ?: MediaTypes.OCI_MANIFEST
                    val digest = Digest.of(bytes).toString()
                    manifests["$repo/$digest"] = mediaType to bytes
                    manifests["$repo/$ref"] = mediaType to bytes
                    if (!ref.startsWith("sha256:")) {
                        tagsByRepo.getOrPut(repo) { ConcurrentHashMap.newKeySet() } += ref
                    }
                    ex.responseHeaders.add("Docker-Content-Digest", digest)
                    ex.sendResponseHeaders(201, -1)
                }

                "DELETE" -> {
                    val removed = manifests.remove("$repo/$ref")
                    if (removed == null) {
                        ex.sendResponseHeaders(404, -1)
                    } else {
                        tagsByRepo[repo]?.remove(ref)
                        ex.sendResponseHeaders(202, -1)
                    }
                }

                else -> ex.sendResponseHeaders(405, -1)
            }
        }

        private fun handleBlob(ex: HttpExchange, rest: String) {
            val (repo, digest) = rest.split("/blobs/", limit = 2)
            val bytes = blobs["$repo/$digest"] ?: return ex.sendResponseHeaders(404, -1)
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            if (ex.requestMethod == "HEAD") {
                ex.responseHeaders.add("Content-Length", bytes.size.toString())
                ex.sendResponseHeaders(200, -1)
            } else {
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }

        private fun handleUpload(ex: HttpExchange, rest: String) {
            val repo = rest.substringBefore("/blobs/uploads")
            when (ex.requestMethod) {
                "POST" -> {
                    ex.requestBody.readAllBytes()
                    val query = ex.requestURI.rawQuery.orEmpty()
                    if ("mount=" in query && "from=" in query) {
                        val digest = URLDecoder.decode(
                            query.substringAfter("mount=").substringBefore("&"),
                            StandardCharsets.UTF_8,
                        )
                        val from = URLDecoder.decode(
                            query.substringAfter("from=").substringBefore("&"),
                            StandardCharsets.UTF_8,
                        )
                        val mounted = blobs["$from/$digest"]
                        if (mounted != null) {
                            blobs["$repo/$digest"] = mounted
                            ex.responseHeaders.add("Location", "/v2/$repo/blobs/$digest")
                            ex.responseHeaders.add("Docker-Content-Digest", digest)
                            ex.sendResponseHeaders(201, -1)
                            return
                        }
                    }
                    val id = UUID.randomUUID().toString()
                    uploads[id] = ByteArrayOutputStream()
                    ex.responseHeaders.add("Location", "/v2/$repo/blobs/uploads/$id")
                    ex.responseHeaders.add("Range", "0-0")
                    ex.sendResponseHeaders(202, -1)
                }

                "PATCH" -> {
                    val id = rest.substringAfterLast("/")
                    val buf = uploads[id] ?: return ex.sendResponseHeaders(404, -1)
                    buf.write(ex.requestBody.readAllBytes())
                    ex.responseHeaders.add("Location", "/v2/$repo/blobs/uploads/$id")
                    ex.responseHeaders.add("Range", "0-${(buf.size() - 1).coerceAtLeast(0)}")
                    ex.sendResponseHeaders(202, -1)
                }

                "PUT" -> {
                    val id = rest.substringAfterLast("/")
                    val buf = uploads.remove(id) ?: ByteArrayOutputStream()
                    buf.write(ex.requestBody.readAllBytes())
                    val data = buf.toByteArray()
                    val rawDigest = ex.requestURI.rawQuery?.substringAfter("digest=")?.substringBefore("&")
                    val digest = rawDigest?.let { URLDecoder.decode(it, StandardCharsets.UTF_8) }
                        ?: Digest.of(data).toString()
                    blobs["$repo/$digest"] = data
                    ex.responseHeaders.add("Location", "/v2/$repo/blobs/$digest")
                    ex.responseHeaders.add("Docker-Content-Digest", digest)
                    ex.sendResponseHeaders(201, -1)
                }

                else -> ex.sendResponseHeaders(405, -1)
            }
        }

        override fun close() {
            val _ = runCatching { proxy.close() }
            server.stop(0)
        }
    }
}
