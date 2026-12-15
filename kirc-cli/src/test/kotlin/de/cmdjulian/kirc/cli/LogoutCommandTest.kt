package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.docker.CredentialHelper
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Registry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class LogoutCommandTest {
    @Test
    fun `logout --all erases credentials stored in credsStore and credHelpers`(@TempDir dir: Path): Unit = runBlocking {
        val bin = Files.createDirectories(dir.resolve("bin"))
        writeHelper(bin, "store", list = """{"https://index.docker.io/v1/":"alice","keychain.example":"bob"}""")
        writeHelper(bin, "ecr", list = null)
        val authfile = dir.resolve("config.json")
        Files.writeString(
            authfile,
            """
            {
              "auths": {"https://index.docker.io/v1/": {}, "stub.example": {}},
              "credsStore": "store",
              "credHelpers": {"123.dkr.ecr.example": "ecr"}
            }
            """.trimIndent(),
        )

        LogoutCommand { CredentialHelper.builder(it).searchPath(bin.toString()).build() }
            .parse(listOf("--all", "--authfile", authfile.toString()))

        erased(bin, "store") shouldContainExactlyInAnyOrder listOf("https://index.docker.io/v1/", "keychain.example", "stub.example")
        erased(bin, "ecr") shouldContainExactlyInAnyOrder listOf("123.dkr.ecr.example")
        DockerConfig.load(authfile).auths.shouldBeEmpty()
    }

    @Test
    fun `logout --all reports credentials it could not erase instead of claiming success`(@TempDir dir: Path): Unit = runBlocking {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val authfile = dir.resolve("config.json")
        Files.writeString(authfile, """{"auths": {"stub.example": {}}, "credsStore": "missing"}""")

        val error = shouldThrow<CliExecutionError> {
            LogoutCommand { CredentialHelper.builder(it).searchPath(bin.toString()).build() }
                .parse(listOf("--all", "--authfile", authfile.toString()))
        }

        error.message shouldContain "docker-credential-missing"
        error.message shouldContain "stub.example"
        DockerConfig.load(authfile).auths.shouldBeEmpty()
    }

    // V130: logout removed only the exact-case key, but lookups match host names ignoring case.
    @Test
    fun `logout removes entries whose key differs only in case`(@TempDir dir: Path): Unit = runBlocking {
        val authfile = dir.resolve("config.json")
        Files.writeString(authfile, """{"auths": {"GHCR.io": {"auth": "dTpw"}, "https://ghcr.io/v2/": {"auth": "dTpw"}, "quay.io": {}}}""")

        LogoutCommand().parse(listOf("--authfile", authfile.toString(), "ghcr.io"))

        val config = DockerConfig.load(authfile)
        config.authEntry(Registry("ghcr.io")).shouldBeNull()
        config.auths.keys shouldContainExactlyInAnyOrder listOf("quay.io")
    }

    // V126: --all failed with a raw IllegalArgumentException on a key without host name, leaving the passwords.
    @Test
    fun `logout --all clears keys without host name`(@TempDir dir: Path): Unit = runBlocking {
        val bin = Files.createDirectories(dir.resolve("bin"))
        writeHelper(bin, "store", list = "{}")
        val authfile = dir.resolve("config.json")
        Files.writeString(
            authfile,
            """{"auths": {"": {}, "ghcr.io": {"auth": "dTpw"}, "quay.io": {"auth": "dTpw"}}, "credsStore": "store"}""",
        )

        LogoutCommand { CredentialHelper.builder(it).searchPath(bin.toString()).build() }
            .parse(listOf("--all", "--authfile", authfile.toString()))

        DockerConfig.load(authfile).auths.shouldBeEmpty()
        erased(bin, "store") shouldContainExactlyInAnyOrder listOf("ghcr.io", "quay.io")
    }

    // V108: `https://host` and `https://index.docker.io/v1/` were rejected as usage errors, unlike docker logout.
    @Test
    fun `logout accepts registry URLs like docker`(@TempDir dir: Path): Unit = runBlocking {
        val authfile = dir.resolve("config.json")
        Files.writeString(authfile, """{"auths": {"https://index.docker.io/v1/": {"auth": "dTpw"}, "reg.example": {"auth": "dTpw"}}}""")

        LogoutCommand().parse(listOf("--authfile", authfile.toString(), "https://reg.example"))
        LogoutCommand().parse(listOf("--authfile", authfile.toString(), "https://index.docker.io/v1/"))

        DockerConfig.load(authfile).auths.shouldBeEmpty()
    }

    // V106: a failing helper erase aborted single-registry logout before the plaintext entry was removed.
    @Test
    fun `logout removes the plaintext entry even if the helper cannot erase`(@TempDir dir: Path): Unit = runBlocking {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val authfile = dir.resolve("config.json")
        Files.writeString(authfile, """{"auths": {"ghcr.io": {"auth": "dTpw"}, "quay.io": {"auth": "dTpw"}}, "credsStore": "missing"}""")

        val error = shouldThrow<CliExecutionError> {
            LogoutCommand { CredentialHelper.builder(it).searchPath(bin.toString()).build() }
                .parse(listOf("--authfile", authfile.toString(), "ghcr.io"))
        }

        error.message shouldContain "ghcr.io"
        error.message shouldContain "docker-credential-missing"
        DockerConfig.load(authfile).auths.keys shouldContainExactlyInAnyOrder listOf("quay.io")
    }

    // V107: logout of a registry without stored credentials created or rewrote the file and reported loggedOut=true.
    @Test
    fun `logout of a registry without credentials neither writes the file nor claims success`(@TempDir dir: Path): Unit = runBlocking {
        val missing = dir.resolve("absent/config.json")
        val lines = mutableListOf<String>()

        LogoutCommand(out = { lines += it }).parse(listOf("--json", "--authfile", missing.toString(), "ghcr.io"))

        Files.exists(missing.parent).shouldBeFalse()
        CliJson.decodeFromString(LogoutOutput.serializer(), lines.single()) shouldBe LogoutOutput("ghcr.io", all = false, loggedOut = false)

        val existing = dir.resolve("config.json")
        val content = """{ "auths": { "https://quay.io": {"auth": "dTpw"} } }"""
        Files.writeString(existing, content)
        lines.clear()

        LogoutCommand(out = { lines += it }).parse(listOf("--authfile", existing.toString(), "ghcr.io"))

        Files.readString(existing) shouldBe content
        lines.single() shouldBe "Not logged in to ghcr.io"
    }

    private fun erased(bin: Path, name: String): List<String> =
        bin.resolve("$name.erased").let { if (Files.exists(it)) Files.readAllLines(it) else emptyList() }

    private fun writeHelper(bin: Path, name: String, list: String?) {
        val listBranch = if (list == null) "echo 'list not supported' >&2; exit 1" else "printf '%s' '$list'"
        val script = bin.resolve("docker-credential-$name")
        Files.writeString(
            script,
            """
            |#!/bin/sh
            |input=${'$'}(cat)
            |case "${'$'}1" in
            |  erase) printf '%s\n' "${'$'}input" >> "${'$'}(dirname "${'$'}0")/$name.erased" ;;
            |  list) $listBranch ;;
            |  *) echo "credentials not found in native keychain"; exit 1 ;;
            |esac
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
    }
}
