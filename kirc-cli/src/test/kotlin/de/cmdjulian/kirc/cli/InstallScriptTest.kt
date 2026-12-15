package de.cmdjulian.kirc.cli

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Runs `scripts/install.sh` with a stubbed `curl` (serving files from a directory instead of GitHub), `uname` and
 * optionally `ldd`, on a PATH that holds only the tools the script needs.
 */
@DisabledOnOs(OS.WINDOWS)
class InstallScriptTest {
    private val script: Path = Path.of(System.getProperty("kirc.installScript", "../scripts/install.sh")).toAbsolutePath()

    private class Result(val exitCode: Int, val output: String)

    private class Env(root: Path) {
        val bin: Path = Files.createDirectories(root.resolve("bin"))
        val server: Path = Files.createDirectories(root.resolve("server"))
        val installDir: Path = root.resolve("install")
        val home: Path = Files.createDirectories(root.resolve("home"))
    }

    private fun env(root: Path, os: String = "Linux", arch: String = "x86_64", shaTool: Boolean = true): Env {
        val env = Env(root)
        val tools = listOf("awk", "tr", "sed", "head", "mktemp", "chmod", "mv", "rm", "cat", "mkdir", "grep", "id") +
            (if (shaTool) listOf("sha256sum", "shasum") else emptyList())
        tools.forEach { tool ->
            val real = System.getenv("PATH").orEmpty().split(File.pathSeparator)
                .map { Path.of(it, tool) }
                .firstOrNull { Files.isExecutable(it) }
            if (real != null) Files.createSymbolicLink(env.bin.resolve(tool), real)
        }
        executable(
            env.bin.resolve("curl"),
            """
            |#!/bin/sh
            |out=""; url=""
            |while [ "${'$'}#" -gt 0 ]; do
            |  case "${'$'}1" in
            |    -o) out="${'$'}2"; shift 2 ;;
            |    http*) url="${'$'}1"; shift ;;
            |    *) shift ;;
            |  esac
            |done
            |file="${env.server}/${'$'}{url##*/}"
            |[ -f "${'$'}file" ] || exit 22
            |if [ -n "${'$'}out" ]; then cat "${'$'}file" > "${'$'}out"; else cat "${'$'}file"; fi
            |
            """.trimMargin(),
        )
        executable(
            env.bin.resolve("uname"),
            """
            |#!/bin/sh
            |case "${'$'}1" in
            |  -s) echo "$os" ;;
            |  -m) echo "$arch" ;;
            |esac
            |
            """.trimMargin(),
        )
        return env
    }

    private fun executable(path: Path, content: String) {
        Files.writeString(path, content)
        path.toFile().setExecutable(true)
    }

    /** Publishes [asset] as a binary that prints `kirc 9.9.9` (or runs [body]) with a matching (or the given) .sha256. */
    private fun publish(env: Env, asset: String, body: String = "echo 'kirc 9.9.9'", sha256: String? = null, withSha: Boolean = true) {
        val binary = env.server.resolve(asset)
        executable(binary, "#!/bin/sh\n$body\n")
        if (withSha) {
            val digest = sha256 ?: MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(binary))
                .joinToString("") { "%02x".format(it) }
            Files.writeString(env.server.resolve("$asset.sha256"), "$digest  $asset\n")
        }
    }

    private fun run(env: Env, vararg extraEnv: Pair<String, String>): Result {
        val process = ProcessBuilder("/bin/sh", script.toString(), "--version", "v9.9.9", "--dir", env.installDir.toString())
            .redirectErrorStream(true)
            .apply {
                environment().clear()
                environment()["PATH"] = env.bin.toString()
                environment()["HOME"] = env.home.toString()
                extraEnv.forEach { (key, value) -> environment()[key] = value }
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(60, TimeUnit.SECONDS) shouldBe true
        return Result(process.exitValue(), output)
    }

    private val Env.installed: Path get() = installDir.resolve("kirc")

    @Test
    fun `installs a binary whose sha256 matches and runs it`(@TempDir root: Path) {
        val env = env(root)
        publish(env, "kirc-linux-amd64")

        val result = run(env)

        result.exitCode shouldBe 0
        result.output shouldContain "Installed kirc to ${env.installed}"
        result.output shouldContain "kirc 9.9.9"
    }

    @Test
    fun `fails on a sha256 mismatch and installs nothing`(@TempDir root: Path) {
        val env = env(root)
        publish(env, "kirc-linux-amd64", sha256 = "0".repeat(64))

        val result = run(env)

        result.exitCode shouldBe 1
        result.output shouldContain "SHA-256 mismatch"
        Files.exists(env.installed).shouldBeFalse()
    }

    @Test
    fun `fails when the sha256 cannot be downloaded and installs nothing`(@TempDir root: Path) {
        val env = env(root)
        publish(env, "kirc-linux-amd64", withSha = false)

        val result = run(env)

        result.exitCode shouldNotBe 0
        result.output shouldContain "kirc-linux-amd64.sha256"
        result.output shouldContain "KIRC_INSECURE_SKIP_VERIFY"
        Files.exists(env.installed).shouldBeFalse()
    }

    @Test
    fun `fails without a SHA-256 tool and installs nothing`(@TempDir root: Path) {
        val env = env(root, shaTool = false)
        publish(env, "kirc-linux-amd64")

        val result = run(env)

        result.exitCode shouldNotBe 0
        result.output shouldContain "sha256sum"
        Files.exists(env.installed).shouldBeFalse()
    }

    @Test
    fun `KIRC_INSECURE_SKIP_VERIFY installs without a sha256 and says so`(@TempDir root: Path) {
        val env = env(root, shaTool = false)
        publish(env, "kirc-linux-amd64", withSha = false)

        val result = run(env, "KIRC_INSECURE_SKIP_VERIFY" to "1")

        result.exitCode shouldBe 0
        result.output shouldContain "not checked against its SHA-256"
        result.output shouldContain "Installed kirc to ${env.installed}"
    }

    @Test
    fun `refuses the glibc linux-arm64 binary on musl`(@TempDir root: Path) {
        val env = env(root, arch = "aarch64")
        // musl's ldd prints its version to stderr and exits 1
        executable(env.bin.resolve("ldd"), "#!/bin/sh\necho 'musl libc (aarch64)' >&2\necho 'Version 1.2.5' >&2\nexit 1\n")
        publish(env, "kirc-linux-arm64")

        val result = run(env)

        result.exitCode shouldNotBe 0
        result.output shouldContain "musl"
        result.output shouldContain "kirc.jar"
        Files.exists(env.installed).shouldBeFalse()
    }

    @Test
    fun `installs linux-arm64 on glibc`(@TempDir root: Path) {
        val env = env(root, arch = "aarch64")
        executable(env.bin.resolve("ldd"), "#!/bin/sh\necho 'ldd (GNU libc) 2.39'\n")
        publish(env, "kirc-linux-arm64")

        val result = run(env)

        result.exitCode shouldBe 0
        result.output shouldContain "kirc 9.9.9"
    }

    @Test
    fun `fails when the installed binary does not run`(@TempDir root: Path) {
        val env = env(root)
        // what a shell reports for a binary whose loader is missing
        publish(env, "kirc-linux-amd64", body = "echo 'kirc: not found' >&2; exit 127")

        val result = run(env)

        result.exitCode shouldNotBe 0
        result.output shouldContain "does not run"
    }

    @Test
    fun `keeps the installed kirc when the new binary does not run`(@TempDir root: Path) {
        val env = env(root)
        Files.createDirectories(env.installDir)
        executable(env.installed, "#!/bin/sh\necho 'kirc 1.0.0'\n")
        publish(env, "kirc-linux-amd64", body = "echo 'kirc: not found' >&2; exit 127")

        val result = run(env)

        result.exitCode shouldNotBe 0
        result.output shouldContain "does not run"
        result.output shouldNotContain "Installed kirc to"
        Files.readString(env.installed) shouldContain "kirc 1.0.0"
        Files.list(env.installDir).use { files -> files.map { it.fileName.toString() }.toList() } shouldBe listOf("kirc")
    }

    @Test
    fun `installs linux-arm64 on glibc that also has the musl loader installed`(@TempDir root: Path) {
        val env = env(root, arch = "aarch64")
        // Debian's musl package (musl-tools) installs /lib/ld-musl-aarch64.so.1 on a glibc system
        val loader = Files.writeString(root.resolve("ld-musl-aarch64.so.1"), "")
        executable(env.bin.resolve("ldd"), "#!/bin/sh\necho 'ldd (Ubuntu GLIBC 2.39-0ubuntu8) 2.39'\n")
        publish(env, "kirc-linux-arm64")

        val result = run(env, "KIRC_MUSL_LOADER" to loader.toString())

        result.exitCode shouldBe 0
        result.output shouldContain "kirc 9.9.9"
    }

    @Test
    fun `installs linux-arm64 when getconf reports glibc and the musl loader exists`(@TempDir root: Path) {
        val env = env(root, arch = "aarch64")
        val loader = Files.writeString(root.resolve("ld-musl-aarch64.so.1"), "")
        executable(env.bin.resolve("getconf"), "#!/bin/sh\n[ \"${'$'}1\" = GNU_LIBC_VERSION ] && echo 'glibc 2.39'\n")
        publish(env, "kirc-linux-arm64")

        val result = run(env, "KIRC_MUSL_LOADER" to loader.toString())

        result.exitCode shouldBe 0
        result.output shouldContain "kirc 9.9.9"
    }

    @Test
    fun `refuses linux-arm64 when only the musl loader tells the libc`(@TempDir root: Path) {
        val env = env(root, arch = "aarch64")
        val loader = Files.writeString(root.resolve("ld-musl-aarch64.so.1"), "")
        publish(env, "kirc-linux-arm64")

        val result = run(env, "KIRC_MUSL_LOADER" to loader.toString())

        result.exitCode shouldNotBe 0
        result.output shouldContain "musl"
        Files.exists(env.installed).shouldBeFalse()
    }
}
