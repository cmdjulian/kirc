package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.docker.CredentialHelper
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Registry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class LoginCommandTest {
    private class FakeIo(
        val terminal: Boolean = true,
        val stdin: String = "",
        val answers: ArrayDeque<String> = ArrayDeque(),
        val secrets: ArrayDeque<String> = ArrayDeque(),
    ) : LoginIo {
        val prompts = mutableListOf<String>()
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()

        override fun stdinIsTerminal() = terminal

        override fun readStdin() = stdin

        override fun prompt(text: String): String? = if (terminal) answers.removeFirst().also { prompts += text } else null

        override fun promptPassword(text: String): String? = if (terminal) secrets.removeFirst().also { prompts += text } else null

        override fun out(line: String) {
            stdout += line
        }

        override fun err(line: String) {
            stderr += line
        }
    }

    /** Accepts only [valid]; records every attempt. */
    private class FakeRegistry(val valid: Credentials? = null) {
        val attempts = mutableListOf<Credentials>()

        // the signature LoginCommand's verify takes; the fake answers the same with and without --insecure
        @Suppress("UnusedParameter", "RedundantSuspendModifier")
        suspend fun verify(registry: Registry, creds: Credentials, insecure: Boolean) {
            attempts += creds
            if (creds != valid) throw UnauthorizedException("GET https://${registry.value}/v2/: 401 Unauthorized")
        }
    }

    private fun login(io: FakeIo, registry: FakeRegistry, vararg args: String) = runBlocking {
        LoginCommand(io = io, verify = registry::verify).parse(args.toList())
    }

    private fun authfile(dir: Path, json: String = "{}"): Path = dir.resolve("config.json").also { Files.writeString(it, json) }

    private fun stored(file: Path, registry: String) = DockerConfig.load(file).authEntry(Registry(registry))?.credentials()

    @Test
    fun `valid stored credentials log in without asking`(@TempDir dir: Path) {
        val file = authfile(dir)
        DockerConfig.of("reg.example", Credentials.basic("alice", "s3cret")).write(file)
        val io = FakeIo()
        val registry = FakeRegistry(valid = Credentials.basic("alice", "s3cret"))

        login(io, registry, "--authfile", file.toString(), "reg.example")

        io.prompts.shouldBeEmpty()
        io.stdout.shouldContainExactly("Authenticating with existing credentials... [Username: alice]", "Login Succeeded")
    }

    @Test
    fun `rejected stored credentials fall back to asking, with the stored user as default`(@TempDir dir: Path) {
        val file = authfile(dir)
        DockerConfig.of("reg.example", Credentials.basic("alice", "old")).write(file)
        val io = FakeIo(answers = ArrayDeque(listOf("")), secrets = ArrayDeque(listOf("new")))
        val registry = FakeRegistry(valid = Credentials.basic("alice", "new"))

        login(io, registry, "--authfile", file.toString(), "reg.example")

        io.prompts.shouldContainExactly("Username (alice): ", "Password: ")
        io.stderr.single() shouldContain "Login did not succeed"
        io.stdout shouldContain "Login Succeeded"
        stored(file, "reg.example") shouldBe Credentials.basic("alice", "new")
    }

    @Test
    fun `a username without password asks for the password and stores the credentials`(@TempDir dir: Path) {
        val file = authfile(dir)
        val io = FakeIo(secrets = ArrayDeque(listOf("pw")))
        val registry = FakeRegistry(valid = Credentials.basic("bob", "pw"))

        login(io, registry, "--authfile", file.toString(), "--username", "bob", "reg.example")

        io.prompts.shouldContainExactly("Password: ")
        stored(file, "reg.example") shouldBe Credentials.basic("bob", "pw")
    }

    @Test
    fun `a piped stdin is the password without --password-stdin`(@TempDir dir: Path) {
        val file = authfile(dir)
        val io = FakeIo(terminal = false, stdin = "pw\n")
        val registry = FakeRegistry(valid = Credentials.basic("bob", "pw"))

        login(io, registry, "--authfile", file.toString(), "-u", "bob", "reg.example")

        registry.attempts.shouldContainExactly(Credentials.basic("bob", "pw"))
        stored(file, "reg.example") shouldBe Credentials.basic("bob", "pw")
    }

    @Test
    fun `--password warns and wrong credentials are not stored`(@TempDir dir: Path) {
        val file = authfile(dir)
        val io = FakeIo()

        shouldThrow<UnauthorizedException> {
            login(io, FakeRegistry(), "--authfile", file.toString(), "-u", "bob", "-p", "wrong", "reg.example")
        }

        io.stderr shouldContain "WARNING! Using --password via the CLI is insecure. Use --password-stdin."
        stored(file, "reg.example").shouldBeNull()
    }

    @Test
    fun `without a terminal and without --username the login fails like docker`(@TempDir dir: Path) {
        val file = authfile(dir)
        val error =
            shouldThrow<CliExecutionError> { login(FakeIo(terminal = false), FakeRegistry(), "--authfile", file.toString(), "reg.example") }
        error.message shouldContain "non-TTY"
    }

    @Test
    fun `an empty password is rejected before contacting the registry`(@TempDir dir: Path) {
        val file = authfile(dir)
        val registry = FakeRegistry()
        shouldThrow<CliExecutionError> {
            login(FakeIo(terminal = false, stdin = "\n"), registry, "--authfile", file.toString(), "-u", "bob", "reg.example")
        }.message shouldContain "password is required"
        registry.attempts.shouldBeEmpty()
    }

    @Test
    fun `--password-stdin needs --username and excludes --password`(@TempDir dir: Path) {
        val file = authfile(dir).toString()
        shouldThrow<UsageError> { login(FakeIo(), FakeRegistry(), "--authfile", file, "--password-stdin", "reg.example") }
        shouldThrow<UsageError> {
            login(FakeIo(), FakeRegistry(), "--authfile", file, "-u", "a", "-p", "b", "--password-stdin", "reg.example")
        }
    }

    @Test
    fun `the registry defaults to docker hub`(@TempDir dir: Path) {
        val file = authfile(dir)
        val registry = FakeRegistry(valid = Credentials.basic("bob", "pw"))

        login(FakeIo(terminal = false, stdin = "pw"), registry, "--authfile", file.toString(), "-u", "bob")

        DockerConfig.load(file).auths.keys shouldContain DockerConfig.registryKey(Registry.DOCKER_HUB)
    }

    @Test
    fun `--get-login prints the stored user`(@TempDir dir: Path) {
        val file = authfile(dir)
        DockerConfig.of("reg.example", Credentials.basic("alice", "s3cret")).write(file)
        val io = FakeIo()

        login(io, FakeRegistry(), "--get-login", "--authfile", file.toString(), "reg.example")

        io.stdout.shouldContainExactly("alice")
        shouldThrow<UsageError> { login(io, FakeRegistry(), "--get-login", "--authfile", file.toString(), "other.example") }
    }

    @Test
    fun `credentials go to the credential helper of the registry`(@TempDir dir: Path) {
        val file = authfile(dir, """{"credHelpers": {"reg.example": "fake"}}""")
        val helper = CredentialHelper.builder("fake").searchPath(writeHelper(dir).toString()).build()
        val registry = FakeRegistry(valid = Credentials.basic("bob", "pw"))

        runBlocking {
            LoginCommand({ helper }, FakeIo(terminal = false, stdin = "pw"), registry::verify)
                .parse(listOf("--authfile", file.toString(), "-u", "bob", "reg.example"))
        }

        Files.readString(dir.resolve("bin/stored")) shouldContain "\"Username\":\"bob\""
        DockerConfig.load(file).auths.keys.shouldBeEmpty()
    }

    // V105: a login into a credential helper left the old plaintext password in auths.
    @Test
    fun `a login into a credential helper removes the plaintext entry of the registry`(@TempDir dir: Path) {
        val file = authfile(dir, """{"auths": {"reg.example": {"auth": "dTpvbGQ="}, "other.example": {}}, "credsStore": "fake"}""")
        val helper = CredentialHelper.builder("fake").searchPath(writeHelper(dir).toString()).build()
        val registry = FakeRegistry(valid = Credentials.basic("bob", "pw"))

        runBlocking {
            LoginCommand({ helper }, FakeIo(terminal = false, stdin = "pw"), registry::verify)
                .parse(listOf("--authfile", file.toString(), "-u", "bob", "reg.example"))
        }

        Files.readString(dir.resolve("bin/stored")) shouldContain "\"Username\":\"bob\""
        DockerConfig.load(file).auths.keys.toList().shouldContainExactly("other.example")
    }

    // V108: `https://host` and `https://index.docker.io/v1/` were rejected as usage errors, unlike docker login.
    @Test
    fun `registry URLs are accepted like docker login`(@TempDir dir: Path) {
        val file = authfile(dir)
        val registry = FakeRegistry(valid = Credentials.basic("bob", "pw"))

        login(FakeIo(terminal = false, stdin = "pw"), registry, "--authfile", file.toString(), "-u", "bob", "https://index.docker.io/v1/")
        login(FakeIo(terminal = false, stdin = "pw"), registry, "--authfile", file.toString(), "-u", "bob", "https://reg.example/v2/")

        DockerConfig.load(file).auths.keys.toList() shouldContainExactlyInAnyOrder listOf(DockerConfig.DOCKER_HUB_KEY, "reg.example")
    }

    // V128: Docker Hub aliases were stored under the Hub key, but looked up under their own name.
    @Test
    fun `Docker Hub aliases log in to Docker Hub`(@TempDir dir: Path) {
        val file = authfile(dir)
        val registry = FakeRegistry(valid = Credentials.basic("bob", "pw"))
        login(FakeIo(terminal = false, stdin = "pw"), registry, "--authfile", file.toString(), "-u", "bob", "registry-1.docker.io")
        val io = FakeIo()

        login(io, registry, "--authfile", file.toString(), "Docker.io")

        io.prompts.shouldBeEmpty()
        io.stdout.shouldContainExactly("Authenticating with existing credentials... [Username: bob]", "Login Succeeded")
        DockerConfig.load(file).auths.keys.toList().shouldContainExactly(DockerConfig.DOCKER_HUB_KEY)
    }

    private fun writeHelper(dir: Path): Path {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val script = bin.resolve("docker-credential-fake")
        Files.writeString(
            script,
            """
            |#!/bin/sh
            |input=${'$'}(cat)
            |case "${'$'}1" in
            |  store) printf '%s' "${'$'}input" > "${'$'}(dirname "${'$'}0")/stored" ;;
            |  *) echo "credentials not found in native keychain"; exit 1 ;;
            |esac
            |
            """.trimMargin(),
        )
        script.toFile().setExecutable(true)
        return bin
    }
}
