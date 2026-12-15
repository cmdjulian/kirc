package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

class UpdateCommandTest {
    @Test
    fun `resolveReleaseAssetName maps native OS and arch and fat JAR`() {
        resolveReleaseAssetName(isNative = false, osName = "Linux", osArch = "amd64") shouldBe "kirc.jar"
        resolveReleaseAssetName(isNative = false, osName = "Windows 11", osArch = "x86_64") shouldBe "kirc.jar"

        resolveReleaseAssetName(isNative = true, osName = "Linux", osArch = "amd64") shouldBe "kirc-linux-amd64"
        resolveReleaseAssetName(isNative = true, osName = "Linux", osArch = "aarch64") shouldBe "kirc-linux-arm64"
        resolveReleaseAssetName(isNative = true, osName = "Mac OS X", osArch = "aarch64") shouldBe "kirc-darwin-arm64"
        resolveReleaseAssetName(isNative = true, osName = "Mac OS X", osArch = "arm64") shouldBe "kirc-darwin-arm64"
        resolveReleaseAssetName(isNative = true, osName = "Windows 11", osArch = "amd64") shouldBe "kirc-windows-amd64.exe"
        resolveReleaseAssetName(isNative = true, osName = "Windows Server 2022", osArch = "x86_64") shouldBe "kirc-windows-amd64.exe"

        shouldThrow<CliExecutionError> {
            resolveReleaseAssetName(isNative = true, osName = "FreeBSD", osArch = "amd64")
        }
        shouldThrow<CliExecutionError> {
            resolveReleaseAssetName(isNative = true, osName = "Linux", osArch = "riscv64")
        }
    }

    @Test
    fun `semver comparison handles stable and pre-release versions`() {
        isNewerVersion("1.7.0", "2.0.0").shouldBeTrue()
        isNewerVersion("2.0.0-RC1", "2.0.0-RC2").shouldBeTrue()
        isNewerVersion("2.0.0-RC2", "2.0.0-RC10").shouldBeTrue()
        isNewerVersion("2.0.0-RC2", "2.0.0").shouldBeTrue()

        isNewerVersion("2.0.0", "2.0.0").shouldBeFalse()
        isNewerVersion("2.0.0", "2.0.0-RC2").shouldBeFalse()
        isNewerVersion("2.0.0-RC2", "1.7.0").shouldBeFalse()
    }

    @Test
    fun `update replaces fat JAR in place after verifying sha256`(@TempDir dir: Path): Unit = runBlocking {
        val jarFile = dir.resolve("kirc.jar")
        Files.writeString(jarFile, "old-jar-bytes")
        val newBytes = "new-jar-bytes-v2.0.0".encodeToByteArray()
        val sha = sha256Hex(newBytes)

        withMockGitHub(
            assetName = "kirc.jar",
            assetBytes = newBytes,
            checksumBody = "$sha  kirc.jar\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = jarFile) },
            )
            cmd.parse(emptyList())
        }

        Files.readAllBytes(jarFile) shouldBe newBytes
    }

    @Test
    fun `update --check does not modify binary`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        val original = "old-native-binary".encodeToByteArray()
        Files.write(binFile, original)

        withMockGitHub(
            assetName = "kirc-linux-amd64",
            assetBytes = "new-native-binary".encodeToByteArray(),
            checksumBody = "${sha256Hex("new-native-binary".encodeToByteArray())}  kirc-linux-amd64\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
            )
            cmd.parse(listOf("--check"))
        }

        Files.readAllBytes(binFile) shouldBe original
    }

    @Test
    fun `update aborts and keeps original file on sha256 mismatch`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        val original = "old-native-binary".encodeToByteArray()
        Files.write(binFile, original)

        withMockGitHub(
            assetName = "kirc-linux-amd64",
            assetBytes = "tampered-binary".encodeToByteArray(),
            checksumBody = "${"0".repeat(64)}  kirc-linux-amd64\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
            )
            val err = shouldThrow<CliExecutionError> {
                cmd.parse(emptyList())
            }
            err.message shouldContain "checksum mismatch"
        }

        Files.readAllBytes(binFile) shouldBe original
        Files.list(dir).use { entries ->
            entries.map { it.fileName.toString() }.toList() shouldBe listOf("kirc")
        }
    }

    @Test
    fun `update aborts and keeps original file when the release has no sha256 asset`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        val original = "old-native-binary".encodeToByteArray()
        Files.write(binFile, original)

        withMockGitHub(
            assetName = "kirc-linux-amd64",
            assetBytes = "unverified-binary".encodeToByteArray(),
            checksumBody = null,
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
            )
            val err = shouldThrow<CliExecutionError> {
                cmd.parse(emptyList())
            }
            err.message shouldContain "kirc-linux-amd64.sha256"
            err.message shouldContain "--insecure-skip-verify"
        }

        Files.readAllBytes(binFile) shouldBe original
        Files.list(dir).use { entries ->
            entries.map { it.fileName.toString() }.toList() shouldBe listOf("kirc")
        }
    }

    @Test
    fun `update --insecure-skip-verify installs a release without sha256 asset`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        Files.writeString(binFile, "old-native-binary")
        val newBytes = "unverified-binary".encodeToByteArray()

        withMockGitHub(
            assetName = "kirc-linux-amd64",
            assetBytes = newBytes,
            checksumBody = null,
            latestTag = "v2.0.0",
        ) { baseUrl ->
            UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
            ).parse(listOf("--insecure-skip-verify"))
        }

        Files.readAllBytes(binFile) shouldBe newBytes
    }

    @Test
    fun `update includes prereleases automatically when current version is a prerelease`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        Files.writeString(binFile, "rc1-binary")
        val rc2Bytes = "rc2-binary".encodeToByteArray()
        val sha = sha256Hex(rc2Bytes)

        withMockGitHub(
            assetName = "kirc-linux-arm64",
            assetBytes = rc2Bytes,
            checksumBody = "$sha  kirc-linux-arm64\n",
            latestTag = "v1.7.0",
            releasesListTags = listOf("v2.0.0-RC2" to true, "v1.7.0" to false),
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "2.0.0-RC1" },
                targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-arm64", targetPath = binFile) },
            )
            cmd.parse(emptyList())
        }

        Files.readAllBytes(binFile) shouldBe rc2Bytes
    }

    @Test
    fun `update skips download when already up to date`(@TempDir dir: Path): Unit = runBlocking {
        val jarFile = dir.resolve("kirc.jar")
        val original = "current-jar".encodeToByteArray()
        Files.write(jarFile, original)

        withMockGitHub(
            assetName = "kirc.jar",
            assetBytes = "should-not-download".encodeToByteArray(),
            checksumBody = "${"a".repeat(64)}  kirc.jar\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "2.0.0" },
                targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = jarFile) },
            )
            cmd.parse(emptyList())
        }

        Files.readAllBytes(jarFile) shouldBe original
    }

    @Test
    fun `update --force replaces binary even when already on latest version`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        Files.writeString(binFile, "old-v2.0.0")
        val forcedBytes = "reinstalled-v2.0.0".encodeToByteArray()
        val sha = sha256Hex(forcedBytes)

        withMockGitHub(
            assetName = "kirc-linux-amd64",
            assetBytes = forcedBytes,
            checksumBody = "$sha  kirc-linux-amd64\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "2.0.0" },
                targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
            )
            cmd.parse(listOf("--force"))
        }

        Files.readAllBytes(binFile) shouldBe forcedBytes
    }

    @Test
    fun `update --check --force on the latest version does not report an update`(@TempDir dir: Path): Unit = runBlocking {
        val jarFile = dir.resolve("kirc.jar").also { Files.writeString(it, "current-jar") }
        val out = ByteArrayOutputStream()
        val prev = System.out
        withMockGitHub(
            assetName = "kirc.jar",
            assetBytes = "unused".encodeToByteArray(),
            checksumBody = "${"a".repeat(64)}  kirc.jar\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val cmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "2.0.0" },
                targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = jarFile) },
            )
            try {
                System.setOut(PrintStream(out, true))
                cmd.parse(listOf("--check", "--force"))
            } finally {
                System.setOut(prev)
            }
        }
        out.toString().trim() shouldBe "kirc is already up to date (2.0.0)."
    }

    @Test
    fun `resolveRunningJarPath rejects exploded and multi-JAR classpaths and accepts fat JAR`(@TempDir dir: Path) {
        val explodedErr = shouldThrow<CliExecutionError> {
            resolveRunningJarPath(cliLocation = dir.toUri().toURL(), coreLocation = dir.toUri().toURL())
        }
        explodedErr.message shouldContain "standalone fat JAR or native binary"

        val cliJar = dir.resolve("kirc-cli.jar").also { Files.writeString(it, "cli") }
        val coreJar = dir.resolve("kirc.jar").also { Files.writeString(it, "core") }
        val multiJarErr = shouldThrow<CliExecutionError> {
            resolveRunningJarPath(cliLocation = cliJar.toUri().toURL(), coreLocation = coreJar.toUri().toURL())
        }
        multiJarErr.message shouldContain "not a multi-JAR distribution"

        val fatJar = dir.resolve("kirc.jar").also { Files.writeString(it, "fat") }
        val fatUrl = fatJar.toUri().toURL()
        resolveRunningJarPath(cliLocation = fatUrl, coreLocation = fatUrl) shouldBe fatJar.toRealPath()
    }

    @Test
    fun `self-update accepts the kirc-jvm executable stub and maps it to the kirc-jvm asset`(@TempDir dir: Path) {
        val stub = dir.resolve("kirc-jvm")
        Files.write(stub, "#!/bin/sh\nexec java -jar \"\$0\" \"\$@\"\n".encodeToByteArray() + byteArrayOf(0x50, 0x4b, 0x03, 0x04))
        val stubUrl = stub.toUri().toURL()

        resolveRunningJarPath(cliLocation = stubUrl, coreLocation = stubUrl) shouldBe stub.toRealPath()
        resolveJvmSelfUpdateTarget(stub) shouldBe
            SelfUpdateTarget(isNative = false, assetName = "kirc-jvm", targetPath = stub, executable = true)
        val versioned = dir.resolve("kirc-2.0.0-jvm").also { Files.copy(stub, it) }
        resolveJvmSelfUpdateTarget(versioned).assetName shouldBe "kirc-jvm"

        val fatJar = dir.resolve("kirc-2.0.0.jar").also { Files.writeString(it, "#!fake") }
        resolveJvmSelfUpdateTarget(fatJar) shouldBe SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = fatJar)

        val notAStub = dir.resolve("kirc-other").also { Files.writeString(it, "PK") }
        val notAStubUrl = notAStub.toUri().toURL()
        shouldThrow<CliExecutionError> {
            resolveRunningJarPath(cliLocation = notAStubUrl, coreLocation = notAStubUrl)
        }.message shouldContain "standalone fat JAR or native binary"
    }

    @Test
    fun `update replaces the kirc-jvm executable from the kirc-jvm asset and keeps it executable`(@TempDir dir: Path): Unit = runBlocking {
        val stub = dir.resolve("kirc-jvm")
        Files.writeString(stub, "#!/bin/sh\nold")
        Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"))
        val newBytes = "#!/bin/sh\nnew-v2.0.0".encodeToByteArray()

        withMockGitHub(
            assetName = "kirc-jvm",
            assetBytes = newBytes,
            checksumBody = "${sha256Hex(newBytes)}  kirc-jvm\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val notWritable = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { resolveJvmSelfUpdateTarget(stub) },
                writableChecker = { false },
            )
            shouldThrow<CliExecutionError> { notWritable.parse(emptyList()) }.message shouldContain "sudo $stub update"

            UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { resolveJvmSelfUpdateTarget(stub) },
            ).parse(emptyList())
        }

        Files.readAllBytes(stub) shouldBe newBytes
        Files.isExecutable(stub).shouldBeTrue()
    }

    @Test
    fun `resolveCliVersion derives version from git properties and fails when missing`() {
        val exactTag = Properties().apply {
            setProperty("git.closest.tag.name", "v2.0.0-RC2")
            setProperty("git.closest.tag.commit.count", "0")
            setProperty("git.commit.id.abbrev", "abc1234")
        }
        resolveCliVersion(exactTag) shouldBe "2.0.0-RC2"

        val ahead = Properties().apply {
            setProperty("git.closest.tag.name", "v2.0.0-RC2")
            setProperty("git.closest.tag.commit.count", "3")
            setProperty("git.commit.id.abbrev", "abc1234")
        }
        resolveCliVersion(ahead) shouldBe "2.0.0-RC2+3.gabc1234"

        val dirty = Properties().apply {
            setProperty("kirc.git.tag", "v2.0.0-RC3")
            setProperty("kirc.git.tag.commit.count", "0")
            setProperty("git.commit.id.abbrev", "abc1234")
            setProperty("git.dirty", "true")
        }
        resolveCliVersion(dirty) shouldBe "2.0.0-RC3+gabc1234.dirty"

        val commitOnly = Properties().apply {
            setProperty("git.commit.id.abbrev", "abc1234")
        }
        resolveCliVersion(commitOnly) shouldBe "0.0.0+gabc1234"

        val customTag = Properties().apply {
            setProperty("kirc.git.tag", "v2.0.0-RC3")
            setProperty("kirc.git.tag.commit.count", "0")
            setProperty("git.closest.tag.name", "v1.3.2.1")
            setProperty("git.closest.tag.commit.count", "250")
        }
        resolveCliVersion(customTag) shouldBe "2.0.0-RC3"

        shouldThrow<IllegalStateException> {
            resolveCliVersion(Properties())
        }
        CliVersion.VERSION.shouldNotBeEmpty()
        Semver.parse(CliVersion.VERSION).shouldNotBeNull()
    }

    @Test
    fun `update prompts to run with sudo when binary location is not writable`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        val original = "protected-binary".encodeToByteArray()
        Files.write(binFile, original)

        withMockGitHub(
            assetName = "kirc-linux-amd64",
            assetBytes = "new-binary".encodeToByteArray(),
            checksumBody = "${sha256Hex("new-binary".encodeToByteArray())}  kirc-linux-amd64\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val nativeCmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
                writableChecker = { false },
            )
            val nativeErr = shouldThrow<CliExecutionError> {
                nativeCmd.parse(emptyList())
            }
            nativeErr.message shouldContain "not writable"
            nativeErr.message shouldContain "sudo $binFile update"
        }

        withMockGitHub(
            assetName = "kirc.jar",
            assetBytes = "new-jar".encodeToByteArray(),
            checksumBody = "${sha256Hex("new-jar".encodeToByteArray())}  kirc.jar\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            val jarCmd = UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = {
                    SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = dir.resolve("kirc.jar"))
                },
                writableChecker = { false },
            )
            val jarErr = shouldThrow<CliExecutionError> {
                jarCmd.parse(emptyList())
            }
            jarErr.message shouldContain "sudo java -jar"
        }

        Files.readAllBytes(binFile) shouldBe original
    }

    @Test
    fun `update renders interactive progress bar on console`(@TempDir dir: Path): Unit = runBlocking {
        val binFile = dir.resolve("kirc")
        Files.writeString(binFile, "old")
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val sha = sha256Hex(payload)
        val errBuf = ByteArrayOutputStream()
        val prevErr = System.err
        System.setErr(PrintStream(errBuf))
        try {
            withMockGitHub(
                assetName = "kirc-linux-amd64",
                assetBytes = payload,
                checksumBody = "$sha  kirc-linux-amd64\n",
                latestTag = "v2.0.0",
            ) { baseUrl ->
                val cmd = UpdateCommand(
                    githubApiBase = baseUrl,
                    currentVersionProvider = { "1.7.0" },
                    targetResolver = { SelfUpdateTarget(isNative = true, assetName = "kirc-linux-amd64", targetPath = binFile) },
                    interactiveConsole = true,
                )
                cmd.parse(emptyList())
            }
        } finally {
            System.setErr(prevErr)
        }

        val stderr = errBuf.toString()
        stderr shouldContain "kirc-linux-amd64"
        stderr shouldContain "done (128.0 KiB)"
    }

    @Test
    fun `cancelling update while it downloads is a cancel, not an I O error`(@TempDir dir: Path): Unit = runBlocking {
        val jarFile = dir.resolve("kirc.jar")
        Files.writeString(jarFile, "old-jar-bytes")
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/repos/cmdjulian/kirc/releases/latest") { ex ->
            val body = """{"tag_name":"v2.0.0","assets":[{"name":"kirc.jar","size":1048576,"browser_download_url":"$baseUrl/download"}]}"""
                .encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        // sends the headers and a first chunk, then stalls until the test is done
        server.createContext("/download") { ex ->
            ex.sendResponseHeaders(200, 1024L * 1024L)
            ex.responseBody.write(ByteArray(1024))
            ex.responseBody.flush()
            release.await(30, TimeUnit.SECONDS)
            ex.close()
        }
        server.start()
        val downloading = CountDownLatch(1)
        val prevErr = System.err
        System.setErr(
            PrintStream(
                object : OutputStream() {
                    override fun write(b: Int) = Unit

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if ("Downloading" in String(b, off, len)) downloading.countDown()
                    }
                },
                true,
            ),
        )
        val failure = AtomicReference<Throwable?>()
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        try {
            val job = scope.launch {
                try {
                    UpdateCommand(
                        githubApiBase = baseUrl,
                        currentVersionProvider = { "1.7.0" },
                        targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = jarFile) },
                        interactiveConsole = false,
                    ).parse(listOf("--insecure-skip-verify"))
                } catch (e: Throwable) {
                    failure.set(e)
                    throw e
                }
            }
            withContext(Dispatchers.IO) { downloading.await(30, TimeUnit.SECONDS) }.shouldBeTrue()

            job.cancel()
            withTimeout(20.seconds) { job.join() }

            failure.get().shouldBeInstanceOf<CancellationException>()
            Files.readString(jarFile) shouldBe "old-jar-bytes"
        } finally {
            System.setErr(prevErr)
            release.countDown()
            scope.cancel()
            server.stop(0)
        }
    }

    private suspend fun withMockGitHub(
        assetName: String,
        assetBytes: ByteArray,
        checksumBody: String?,
        latestTag: String,
        releasesListTags: List<Pair<String, Boolean>> = listOf(latestTag to false),
        block: suspend (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        // a release without the .sha256 asset when checksumBody is null
        val checksumAssetJson = checksumBody?.let {
            """,
                {
                  "name": "$assetName.sha256",
                  "size": ${it.length},
                  "browser_download_url": "$baseUrl/download/$assetName.sha256"
                }"""
        }.orEmpty()

        fun releaseJson(tag: String, prerelease: Boolean): String = """
            {
              "tag_name": "$tag",
              "prerelease": $prerelease,
              "draft": false,
              "html_url": "$baseUrl/releases/tag/$tag",
              "assets": [
                {
                  "name": "$assetName",
                  "size": ${assetBytes.size},
                  "browser_download_url": "$baseUrl/download/$assetName"
                }$checksumAssetJson
              ]
            }
        """.trimIndent()

        server.createContext("/repos/cmdjulian/kirc/releases/latest") { ex ->
            val body = releaseJson(latestTag, prerelease = false).encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repos/cmdjulian/kirc/releases") { ex ->
            val items = releasesListTags.joinToString(",") { (tag, pre) -> releaseJson(tag, pre) }
            val body = "[$items]".encodeToByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/download/$assetName") { ex ->
            ex.sendResponseHeaders(200, assetBytes.size.toLong())
            ex.responseBody.use { it.write(assetBytes) }
        }
        if (checksumBody != null) {
            server.createContext("/download/$assetName.sha256") { ex ->
                val body = checksumBody.encodeToByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            block(baseUrl)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `stale update downloads are deleted, fresh ones and unrelated files are kept`(@TempDir dir: Path) {
        val now = Instant.parse("2026-12-06T12:00:00Z")
        fun file(name: String, age: Duration): Path = dir.resolve(name).also {
            Files.writeString(it, "partial")
            Files.setLastModifiedTime(it, FileTime.from(now.minus(age)))
        }
        val stale = file(".kirc-update-1.tmp", STALE_UPDATE_TEMP_AGE.plusMinutes(1))
        val running = file(".kirc-update-2.tmp", Duration.ofSeconds(5))
        val unrelated = file("other.tmp", Duration.ofDays(1))

        deleteStaleUpdateTempFiles(dir, now)

        Files.exists(stale).shouldBeFalse()
        Files.exists(running).shouldBeTrue()
        Files.exists(unrelated).shouldBeTrue()
    }

    @Test
    fun `update removes downloads left behind by a killed update and leaves no temp file`(@TempDir dir: Path): Unit = runBlocking {
        val jarFile = dir.resolve("kirc.jar")
        Files.writeString(jarFile, "old-jar-bytes")
        val leftover = dir.resolve(".kirc-update-123.tmp")
        Files.writeString(leftover, "partial download of a killed update")
        Files.setLastModifiedTime(leftover, FileTime.from(Instant.now().minus(Duration.ofHours(1))))
        val newBytes = "new-jar-bytes-v2.0.0".encodeToByteArray()

        withMockGitHub(
            assetName = "kirc.jar",
            assetBytes = newBytes,
            checksumBody = "${sha256Hex(newBytes)}  kirc.jar\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            UpdateCommand(
                githubApiBase = baseUrl,
                currentVersionProvider = { "1.7.0" },
                targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = jarFile) },
            ).parse(emptyList())
        }

        Files.readAllBytes(jarFile) shouldBe newBytes
        Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList() } shouldBe listOf("kirc.jar")
    }

    @Test
    fun `a failed update leaves no temp file behind`(@TempDir dir: Path): Unit = runBlocking {
        val jarFile = dir.resolve("kirc.jar")
        Files.writeString(jarFile, "old-jar-bytes")

        withMockGitHub(
            assetName = "kirc.jar",
            assetBytes = "new-jar-bytes".encodeToByteArray(),
            checksumBody = "${"0".repeat(64)}  kirc.jar\n",
            latestTag = "v2.0.0",
        ) { baseUrl ->
            shouldThrow<CliExecutionError> {
                UpdateCommand(
                    githubApiBase = baseUrl,
                    currentVersionProvider = { "1.7.0" },
                    targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = jarFile) },
                ).parse(emptyList())
            }
        }

        Files.readString(jarFile) shouldBe "old-jar-bytes"
        Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList() } shouldBe listOf("kirc.jar")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
